/*
 * Copyright (C) 2010-2020 Tobias Brunner
 * Copyright (C) 2012 Giuliano Grassi
 * Copyright (C) 2012 Ralf Sager
 *
 * Copyright (C) secunet Security Networks AG
 *
 * This program is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by the
 * Free Software Foundation; either version 2 of the License, or (at your
 * option) any later version.  See <http://www.fsf.org/copyleft/gpl.txt>.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY
 * or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * for more details.
 */

#include <errno.h>
#include <unistd.h>
#include <pthread.h>

#include "android_jni.h"
#include "android_service.h"
#include "android_dns_proxy.h"
#include "voany_sim.h"
#include "../charonservice.h"
#include "../vpnservice_builder.h"

#include <daemon.h>
#include <library.h>
#include <voany_lwip.h>
#include <ipsec.h>
#include <sa/task.h>
#include <processing/jobs/callback_job.h>
#include <threading/rwlock.h>
#include <threading/thread.h>

typedef struct private_android_service_t private_android_service_t;

/**
 * private data of Android service
 */
struct private_android_service_t {

	/**
	 * public interface
	 */
	android_service_t public;

	/**
	 * credential set
	 */
	android_creds_t *creds;

	/**
	 * current IKE_SA
	 */
	ike_sa_t *ike_sa;

	/**
	 * configuration settings
	 */
	settings_t *settings;

	/**
	 * lock to safely access the TUN device fd
	 */
	rwlock_t *lock;

	/**
	 * TUN device file descriptor
	 */
	int tunfd;
	bool userspace;

	/**
	 * MTU of TUN device
	 */
	int mtu;

	/**
	 * DNS proxy
	 */
	android_dns_proxy_t *dns_proxy;

	/**
	 * Whether to use the DNS proxy or not
	 */
	bool use_dns_proxy;

	/**
	 * Tracked outgoing INFORMATIONAL exchange for strict MOBIKE verification
	 */
	uint32_t pending_info_mid;
	uint64_t pending_info_gen;
	uint64_t pending_info_retransmit_gen;
	bool pending_info_valid;
	bool pending_info_is_update;
	bool pending_info_has_natd;
};

static pthread_mutex_t active_service_lock = PTHREAD_MUTEX_INITIALIZER;
static private_android_service_t *active_service = NULL;

CALLBACK(send_esp, void,
	void *data, esp_packet_t *packet, bool encap)
{
	charon->sender->send_no_marker(charon->sender, (packet_t*)packet);
}

static void log_tcp_probe(ip_packet_t *packet, const char *direction)
{
    chunk_t bytes=packet->get_encoding(packet);
    size_t h;
    unsigned int src, dst;
    if(packet->get_next_header(packet)!=IPPROTO_TCP || bytes.len<40)return;
    h=(bytes.ptr[0]>>4)==6 ? 40 : (bytes.ptr[0]&15)*4;
    if(bytes.len<h+20 || !(bytes.ptr[h+13]&6))return;
    src=(bytes.ptr[h]<<8)|bytes.ptr[h+1];dst=(bytes.ptr[h+2]<<8)|bytes.ptr[h+3];
    DBG1(DBG_DMN,"VoAny %s TCP flags=0x%02x %H:%u -> %H:%u",direction,
         bytes.ptr[h+13],packet->get_source(packet),src,packet->get_destination(packet),dst);
}

static void userspace_output(const void *data,size_t length)
{
    chunk_t bytes=chunk_alloc(length);memcpy(bytes.ptr,data,length);
    ip_packet_t *packet=ip_packet_create(bytes);
    if(packet){log_tcp_probe(packet,"outbound");ipsec->processor->queue_outbound(ipsec->processor,packet);}
}

CALLBACK(deliver_plain, void,
	private_android_service_t *this, ip_packet_t *packet)
{
	chunk_t encoding;
	ssize_t len;

	encoding = packet->get_encoding(packet);
    log_tcp_probe(packet,"inbound");
    if (packet->get_next_header(packet) == IPPROTO_ESP)
    {
        DBG1(DBG_DMN, "VoAny IMS ESP inbound from ePDG, %zu bytes", encoding.len);
    }

	this->lock->read_lock(this->lock);
	if (this->tunfd < 0)
	{	/* the TUN device is already closed */
		this->lock->unlock(this->lock);
		packet->destroy(packet);
		return;
	}
	if(this->userspace) {
        voany_lwip_input(encoding.ptr,encoding.len);this->lock->unlock(this->lock);packet->destroy(packet);return;
    }
	len = write(this->tunfd, encoding.ptr, encoding.len);
	this->lock->unlock(this->lock);

	if (len < 0 || len != encoding.len)
	{
		DBG1(DBG_DMN, "failed to write packet to TUN device: %s",
			 strerror(errno));
	}
	packet->destroy(packet);
}

CALLBACK(receiver_esp_cb, void,
	void *data, packet_t *packet)
{
	esp_packet_t *esp_packet;

	esp_packet = esp_packet_create_from_packet(packet);
	ipsec->processor->queue_inbound(ipsec->processor, esp_packet);
}

/**
 * Job handling outbound plaintext packets
 */
static job_requeue_t handle_plain(private_android_service_t *this)
{
	ip_packet_t *packet;
	chunk_t raw;
	fd_set set;
	ssize_t len;
	int tunfd;
	bool old, dns_proxy;
	timeval_t tv = {
		/* check every second if tunfd is still valid */
		.tv_sec = 1,
	};

	FD_ZERO(&set);

	this->lock->read_lock(this->lock);
	if (this->tunfd < 0)
	{	/* the TUN device is already closed */
		this->lock->unlock(this->lock);
		return JOB_REQUEUE_NONE;
	}
	tunfd = this->tunfd;
	FD_SET(tunfd, &set);
	/* cache this while we have the lock */
	dns_proxy = this->use_dns_proxy;
	this->lock->unlock(this->lock);

	old = thread_cancelability(TRUE);
	len = select(tunfd + 1, &set, NULL, NULL, &tv);
	thread_cancelability(old);

	if (len < 0)
	{
		if (errno == EBADF)
		{	/* the TUN device got closed just before calling select(), retry */
			return JOB_REQUEUE_FAIR;
		}
		DBG1(DBG_DMN, "select on TUN device failed: %s", strerror(errno));
		return JOB_REQUEUE_NONE;
	}
	else if (len == 0)
	{	/* timeout, check again right away */
		return JOB_REQUEUE_DIRECT;
	}

	raw = chunk_alloc(this->mtu);
	len = read(tunfd, raw.ptr, raw.len);
	if (len < 0)
	{
		DBG1(DBG_DMN, "reading from TUN device failed: %s", strerror(errno));
		chunk_free(&raw);
		return JOB_REQUEUE_FAIR;
	}
	raw.len = len;

	packet = ip_packet_create(raw);
	if (packet)
	{
        log_tcp_probe(packet,"outbound");
		if (packet->get_next_header(packet) == IPPROTO_ESP)
        {
            chunk_t payload = packet->get_payload(packet);
            if (payload.len >= 12)
            {
                DBG1(DBG_DMN, "VoAny IMS ESP outbound, SPI=0x%08x UDP=%u -> %u (%zu bytes)",
                     untoh32(payload.ptr), untoh16(payload.ptr + 8), untoh16(payload.ptr + 10), raw.len);
            }
        }
        if (!dns_proxy || !this->dns_proxy->handle(this->dns_proxy, packet))
		{
			ipsec->processor->queue_outbound(ipsec->processor, packet);
		}
	}
	else
	{
		DBG1(DBG_DMN, "invalid IP packet read from TUN device");
	}
	return JOB_REQUEUE_DIRECT;
}

/**
 * Add a route to the TUN device builder
 */
static bool add_route(vpnservice_builder_t *builder, host_t *net,
					  uint8_t prefix)
{
	/* if route is 0.0.0.0/0, split it into two routes 0.0.0.0/1 and
	 * 128.0.0.0/1 because otherwise it would conflict with the current default
	 * route.  likewise for IPv6 with ::/0. */
	if (net->is_anyaddr(net) && prefix == 0)
	{
		bool success;

		success = add_route(builder, net, 1);
		if (net->get_family(net) == AF_INET)
		{
			net = host_create_from_string("128.0.0.0", 0);
		}
		else
		{
			net = host_create_from_string("8000::", 0);
		}
		success = success && add_route(builder, net, 1);
		net->destroy(net);
		return success;
	}
	return builder->add_route(builder, net, prefix);
}

/**
 * Generate and set routes from installed IPsec policies
 */
static bool add_routes(vpnservice_builder_t *builder, child_sa_t *child_sa)
{
	traffic_selector_t *src_ts, *dst_ts;
	enumerator_t *enumerator;
	bool success = TRUE;

	enumerator = child_sa->create_policy_enumerator(child_sa);
	while (success && enumerator->enumerate(enumerator, &src_ts, &dst_ts))
	{
		host_t *net;
		uint8_t prefix;

		dst_ts->to_subnet(dst_ts, &net, &prefix);
		success = add_route(builder, net, prefix);
		net->destroy(net);
	}
	enumerator->destroy(enumerator);
	return success;
}

/**
 * Add DNS servers to the builder
 */
static bool add_dns_servers(vpnservice_builder_t *builder, ike_sa_t *ike_sa)
{
	enumerator_t *enumerator;
	configuration_attribute_type_t type;
	chunk_t data;
	bool handled;
	host_t *dns;

	enumerator = ike_sa->create_attribute_enumerator(ike_sa);
	while (enumerator->enumerate(enumerator, &type, &data, &handled))
	{
		switch (type)
		{
			case INTERNAL_IP4_DNS:
				dns = host_create_from_chunk(AF_INET, data, 0);
				break;
			case INTERNAL_IP6_DNS:
				dns = host_create_from_chunk(AF_INET6, data, 0);
				break;
			default:
				continue;
		}
		if (dns && !dns->is_anyaddr(dns))
		{
			builder->add_dns(builder, dns);
		}
		DESTROY_IF(dns);
	}
	enumerator->destroy(enumerator);
	return TRUE;
}

/**
 * Setup a new TUN device for the supplied SAs, also queues a job that
 * reads packets from this device.
 * Additional information such as DNS servers are gathered in appropriate
 * listeners asynchronously.  To be sure every required bit of information is
 * available this should be called after the CHILD_SA has been established.
 */
static bool setup_tun_device(private_android_service_t *this,
							 ike_sa_t *ike_sa, child_sa_t *child_sa)
{
	vpnservice_builder_t *builder;
	enumerator_t *enumerator;
	bool vip_found = FALSE, already_registered = FALSE;
	host_t *vip;
	int tunfd;
	chunk_t ipv4=chunk_empty, ipv6=chunk_empty;

	DBG1(DBG_DMN, "setting up TUN device for CHILD_SA %s{%u}",
		 child_sa->get_name(child_sa), child_sa->get_unique_id(child_sa));

	builder = charonservice->get_vpnservice_builder(charonservice);

	voany_reset_inner_addresses();
	enumerator = ike_sa->create_virtual_ip_enumerator(ike_sa, TRUE);
	while (enumerator->enumerate(enumerator, &vip))
	{
		if (!vip->is_anyaddr(vip))
		{
			if (!builder->add_address(builder, vip))
			{
				break;
			}
			vip_found = TRUE;
			voany_report_address(vip, FALSE);
            if(vip->get_family(vip)==AF_INET)ipv4=vip->get_address(vip);
            else if(vip->get_family(vip)==AF_INET6)ipv6=vip->get_address(vip);
		}
	}
	enumerator->destroy(enumerator);

	if (!vip_found)
	{
		DBG1(DBG_DMN, "setting up TUN device failed, no virtual IP found");
		return FALSE;
	}
    if(this->userspace) {
        if(!voany_lwip_start(ipv4.ptr,ipv6.ptr,this->mtu,userspace_output))return FALSE;
        if(this->tunfd<0) {
            charon->receiver->add_esp_cb(charon->receiver, receiver_esp_cb, NULL);
            ipsec->processor->register_inbound(ipsec->processor, deliver_plain, this);
            ipsec->processor->register_outbound(ipsec->processor, send_esp, NULL);
        }
        this->lock->write_lock(this->lock);this->tunfd=0;this->lock->unlock(this->lock);
        DBG1(DBG_DMN,"VoAny lwIP interface active; no Android TUN established");return TRUE;
    }
	if (!add_dns_servers(builder, ike_sa) ||
		!add_routes(builder, child_sa) ||
		!builder->set_mtu(builder, this->mtu))
	{
		return FALSE;
	}

	tunfd = builder->establish(builder);
	if (tunfd == -1)
	{
		return FALSE;
	}

	this->lock->write_lock(this->lock);
	if (this->tunfd > 0)
	{	/* close previously opened TUN device */
		close(this->tunfd);
		already_registered = true;
	}
	this->tunfd = tunfd;
	this->lock->unlock(this->lock);

	DBG1(DBG_DMN, "successfully created TUN device");

	if (!already_registered)
	{
		charon->receiver->add_esp_cb(charon->receiver, receiver_esp_cb, NULL);
		ipsec->processor->register_inbound(ipsec->processor, deliver_plain, this);
		ipsec->processor->register_outbound(ipsec->processor, send_esp, NULL);
		this->dns_proxy->register_cb(this->dns_proxy, deliver_plain, this);

		lib->processor->queue_job(lib->processor,
			(job_t*)callback_job_create((callback_job_cb_t)handle_plain, this,
									NULL, callback_job_cancel_thread));
	}
	return TRUE;
}

/**
 * Setup a new TUN device based on the existing one, but without DNS server.
 */
static bool setup_tun_device_without_dns(private_android_service_t *this)
{
	vpnservice_builder_t *builder;
	int tunfd;

	if(this->userspace)return TRUE;
	DBG1(DBG_DMN, "setting up TUN device without DNS");

	builder = charonservice->get_vpnservice_builder(charonservice);

	tunfd = builder->establish_no_dns(builder);
	if (tunfd == -1)
	{
		return FALSE;
	}

	this->lock->write_lock(this->lock);
	if (this->tunfd > 0)
	{	/* close previously opened TUN device, this should always be the case */
		close(this->tunfd);
	}
	this->tunfd = tunfd;
	this->lock->unlock(this->lock);

	DBG1(DBG_DMN, "successfully created TUN device without DNS");
	return TRUE;
}

/**
 * Close the current tun device
 */
static void close_tun_device(private_android_service_t *this)
{
	int tunfd;

	this->lock->write_lock(this->lock);
	if (this->tunfd < 0)
	{	/* already closed (or never created) */
		this->lock->unlock(this->lock);
		return;
	}
	tunfd = this->tunfd;
	this->tunfd = -1;
	this->lock->unlock(this->lock);

	this->dns_proxy->unregister_cb(this->dns_proxy, deliver_plain);
	ipsec->processor->unregister_outbound(ipsec->processor, send_esp);
	ipsec->processor->unregister_inbound(ipsec->processor, deliver_plain);
	charon->receiver->del_esp_cb(charon->receiver, receiver_esp_cb);
	if(this->userspace)voany_lwip_stop();else close(tunfd);
}

/**
 * Terminate the IKE_SA with the given unique ID
 */
CALLBACK(terminate, job_requeue_t,
	uint32_t *id)
{
	charon->controller->terminate_ike(charon->controller, *id, FALSE,
									  controller_cb_empty, NULL, LEVEL_SILENT, 0);
	return JOB_REQUEUE_NONE;
}

/**
 * Reestablish the IKE_SA with the given unique ID
 */
CALLBACK(reestablish, job_requeue_t,
	uint32_t *id)
{
	ike_sa_t *ike_sa;

	ike_sa = charon->ike_sa_manager->checkout_by_id(charon->ike_sa_manager, *id);
	if (ike_sa)
	{
		if (ike_sa->reauth(ike_sa) == DESTROY_ME)
		{
			charon->ike_sa_manager->checkin_and_destroy(charon->ike_sa_manager,
														ike_sa);
		}
		else
		{
			charon->ike_sa_manager->checkin(charon->ike_sa_manager, ike_sa);
		}
	}
	return JOB_REQUEUE_NONE;
}

METHOD(listener_t, ike_updown, bool,
	private_android_service_t *this, ike_sa_t *ike_sa, bool up)
{
	/* this callback is only registered during initiation, so if the IKE_SA
	 * goes down we assume some kind of authentication error, more specific
	 * errors are caught in the alert() handler */
	if (this->ike_sa == ike_sa && !up)
	{
		charonservice->update_status(charonservice,
									 CHARONSERVICE_AUTH_ERROR);
		return FALSE;
	}
	return TRUE;
}

METHOD(listener_t, ike_rekey, bool,
	private_android_service_t *this, ike_sa_t *old, ike_sa_t *new)
{
	if (this->ike_sa == old)
	{
		this->ike_sa = new;
	}
	return TRUE;
}

static bool has_mobike_task(ike_sa_t *ike_sa, task_queue_t queue)
{
	enumerator_t *enumerator;
	task_t *task;
	bool found = FALSE;

	enumerator = ike_sa->create_task_enumerator(ike_sa, queue);
	while (enumerator->enumerate(enumerator, &task))
	{
		if (task->get_type(task) == TASK_IKE_MOBIKE)
		{
			found = TRUE;
			break;
		}
	}
	enumerator->destroy(enumerator);
	return found;
}

typedef struct {
	private_android_service_t *service;
	uint32_t ike_id;
	uint64_t gen;
} dpd_verify_t;

CALLBACK(verify_dpd_complete, job_requeue_t,
	dpd_verify_t *data)
{
	ike_sa_t *ike_sa;
	bool verified = FALSE, mobike = FALSE;

	pthread_mutex_lock(&active_service_lock);
	if (data->service != active_service || !charonservice)
	{
		pthread_mutex_unlock(&active_service_lock);
		return JOB_REQUEUE_NONE;
	}
	pthread_mutex_unlock(&active_service_lock);

	ike_sa = charon->ike_sa_manager->checkout_by_id(charon->ike_sa_manager, data->ike_id);
	if (ike_sa)
	{
		if (ike_sa->get_state(ike_sa) == IKE_ESTABLISHED &&
			voany_mobility_get_generation() == data->gen &&
			!has_mobike_task(ike_sa, TASK_QUEUE_ACTIVE) &&
			!has_mobike_task(ike_sa, TASK_QUEUE_QUEUED))
		{
			mobike = ike_sa->supports_extension(ike_sa, EXT_MOBIKE);
			verified = TRUE;
		}
		charon->ike_sa_manager->checkin(charon->ike_sa_manager, ike_sa);
	}
	if (verified)
	{
		DBG1(DBG_DMN, "VoAny MOBIKE path verified (same-IP DPD clean) gen=%llu",
			 (unsigned long long)data->gen);
		voany_report_mobility_event(mobike, VOANY_MOBILITY_VERIFIED, data->gen, 0);
	}
	return JOB_REQUEUE_NONE;
}

METHOD(listener_t, ike_update, bool,
	private_android_service_t *this, ike_sa_t *ike_sa, host_t *local, host_t *remote)
{
	if (this->ike_sa == ike_sa)
	{
		DBG1(DBG_DMN, "VoAny MOBIKE outer endpoint updated: %#H -> %#H", local, remote);
		voany_report_mobility_event(ike_sa->supports_extension(ike_sa, EXT_MOBIKE),
									VOANY_MOBILITY_ENDPOINT_UPDATED,
									voany_mobility_get_generation(), 0);
	}
	return TRUE;
}

METHOD(listener_t, message, bool,
	private_android_service_t *this, ike_sa_t *ike_sa, message_t *message,
	bool incoming, bool plain)
{
	if (this->ike_sa != ike_sa || !plain ||
		message->get_exchange_type(message) != INFORMATIONAL ||
		ike_sa->get_state(ike_sa) != IKE_ESTABLISHED)
	{
		return TRUE;
	}

	if (!incoming && message->get_request(message))
	{
		uint32_t mid = message->get_message_id(message);
		uint64_t gen = voany_mobility_get_generation();
		bool is_update = message->get_notify(message, UPDATE_SA_ADDRESSES) != NULL;
		bool has_natd = message->get_notify(message, NAT_DETECTION_SOURCE_IP) != NULL;

		this->lock->write_lock(this->lock);
		this->pending_info_mid = mid;
		this->pending_info_gen = gen;
		this->pending_info_retransmit_gen = gen;
		this->pending_info_is_update = is_update;
		this->pending_info_has_natd = has_natd;
		this->pending_info_valid = TRUE;
		this->lock->unlock(this->lock);

		if (is_update)
		{
			DBG1(DBG_DMN, "VoAny MOBIKE TX UPDATE_SA_ADDRESSES mid=%u gen=%llu",
				 mid, (unsigned long long)gen);
		}
		return TRUE;
	}

	if (incoming && !message->get_request(message))
	{
		uint32_t mid = message->get_message_id(message);
		uint64_t cur_gen = voany_mobility_get_generation();
		bool mobike = ike_sa->supports_extension(ike_sa, EXT_MOBIKE);
		uint32_t p_mid;
		uint64_t p_gen, p_rtx_gen;
		bool p_valid, p_is_update;

		this->lock->read_lock(this->lock);
		p_mid = this->pending_info_mid;
		p_gen = this->pending_info_gen;
		p_rtx_gen = this->pending_info_retransmit_gen;
		p_valid = this->pending_info_valid;
		p_is_update = this->pending_info_is_update;
		this->lock->unlock(this->lock);

		if (!p_valid || mid != p_mid || (p_gen != cur_gen && p_rtx_gen != cur_gen))
		{
			DBG1(DBG_DMN, "VoAny MOBIKE ignoring stale INFORMATIONAL reply mid=%u (expected mid=%u gen=%llu/%llu cur=%llu)",
				 mid, p_mid, (unsigned long long)p_gen, (unsigned long long)p_rtx_gen, (unsigned long long)cur_gen);
			return TRUE;
		}
		if (has_mobike_task(ike_sa, TASK_QUEUE_QUEUED))
		{
			DBG1(DBG_DMN, "VoAny MOBIKE ignoring reply mid=%u; newer MOBIKE roam queued", mid);
			return TRUE;
		}

		host_t *dst = message->get_destination(message);
		host_t *src = message->get_source(message);
		host_t *me = ike_sa->get_my_host(ike_sa);
		host_t *other = ike_sa->get_other_host(ike_sa);
		bool endpoint_changed = (dst && me && !dst->equals(dst, me)) ||
								(src && other && !src->equals(src, other));

		if (endpoint_changed)
		{
			/* Round 1 routability check reply; ike_mobike will now send Round 2 UPDATE_SA_ADDRESSES */
			DBG1(DBG_DMN, "VoAny MOBIKE probe reply mid=%u gen=%llu (awaiting UPDATE_SA_ADDRESSES)",
				 mid, (unsigned long long)cur_gen);
			voany_report_mobility_event(mobike, VOANY_MOBILITY_PROBE_OK, cur_gen, 0);
		}
		else if (p_is_update)
		{
			/* Round 2 UPDATE_SA_ADDRESSES response must carry COOKIE2 per RFC 4555 */
			if (message->get_notify(message, COOKIE2) != NULL)
			{
				DBG1(DBG_DMN, "VoAny MOBIKE UPDATE_SA_ADDRESSES verified mid=%u gen=%llu",
					 mid, (unsigned long long)cur_gen);
				voany_report_mobility_event(mobike, VOANY_MOBILITY_VERIFIED, cur_gen, 1);
			}
			else
			{
				DBG1(DBG_DMN, "VoAny MOBIKE UPDATE_SA_ADDRESSES reply missing COOKIE2 mid=%u", mid);
			}
		}
		else
		{
			/* Same-IP path check / DPD: wait briefly until ike_mobike->process_i finishes NAT-D evaluation */
			dpd_verify_t *verify = malloc_thing(dpd_verify_t);
			verify->service = this;
			verify->ike_id = ike_sa->get_unique_id(ike_sa);
			verify->gen = cur_gen;
			lib->scheduler->schedule_job_ms(lib->scheduler,
				(job_t*)callback_job_create((callback_job_cb_t)verify_dpd_complete,
											verify, free, NULL), 30);
		}
	}
	return TRUE;
}

METHOD(listener_t, ike_reestablish_post_redirect, bool,
	private_android_service_t *this, ike_sa_t *old, ike_sa_t *new,
	bool initiated)
{
	if (this->ike_sa == old && initiated)
	{	/* if we get redirected during IKE_AUTH we just migrate to the new SA,
		 * we don't have a TUN device yet, so reinstalling it without DNS would
		 * fail (and using the DNS proxy is not required anyway) */
		this->ike_sa = new;
	}
	return TRUE;
}

METHOD(listener_t, ike_reestablish_pre, bool,
	private_android_service_t *this, ike_sa_t *old, ike_sa_t *new)
{
	if (this->ike_sa == old)
	{
		/* enable DNS proxy so hosts are properly resolved while the TUN device
		 * is still active */
		this->lock->write_lock(this->lock);
		this->use_dns_proxy = TRUE;
		this->lock->unlock(this->lock);
		/* if DNS servers are installed that are only reachable through the VPN
		 * the DNS proxy doesn't help, so uninstall DNS servers */
		if (!setup_tun_device_without_dns(this))
		{
			DBG1(DBG_DMN, "failed to setup TUN device without DNS");
			charonservice->update_status(charonservice,
										 CHARONSERVICE_GENERIC_ERROR);
		}
	}
	return TRUE;
}

METHOD(listener_t, ike_reestablish_post, bool,
	private_android_service_t *this, ike_sa_t *old, ike_sa_t *new,
	bool initiated)
{
	if (this->ike_sa == old && initiated)
	{
		this->ike_sa = new;
		/* re-register hook to detect initiation failures */
		this->public.listener.ike_updown = _ike_updown;
		/* if the IKE_SA got deleted by the responder we get the child_down()
		 * event on the old IKE_SA after this hook has been called, so they
		 * get ignored and thus we trigger the event here */
		charonservice->update_status(charonservice,
									 CHARONSERVICE_CHILD_STATE_DOWN);
	}
	return TRUE;
}

METHOD(listener_t, child_updown, bool,
	private_android_service_t *this, ike_sa_t *ike_sa, child_sa_t *child_sa,
	bool up)
{
	if (this->ike_sa == ike_sa)
	{
		if (up)
		{
			voany_report_mobility_event(ike_sa->supports_extension(ike_sa, EXT_MOBIKE),
										VOANY_MOBILITY_CAPABILITY,
										voany_mobility_get_generation(), 0);
			/* disable the hooks registered to catch initiation failures */
			this->public.listener.ike_updown = NULL;
			/* enable hooks to handle reauthentications */
			this->public.listener.ike_reestablish_pre = _ike_reestablish_pre;
			this->public.listener.ike_reestablish_post = _ike_reestablish_post;
			/* CHILD_SA is up so we can disable the DNS proxy we enabled to
			 * reestablish the SA */
			this->lock->write_lock(this->lock);
			this->use_dns_proxy = FALSE;
			this->lock->unlock(this->lock);
			if (!setup_tun_device(this, ike_sa, child_sa))
			{
				DBG1(DBG_DMN, "failed to setup TUN device");
				charonservice->update_status(charonservice,
											 CHARONSERVICE_GENERIC_ERROR);
				return FALSE;

			}
			charonservice->update_status(charonservice,
										 CHARONSERVICE_CHILD_STATE_UP);
		}
		else
		{
			charonservice->update_status(charonservice,
										 CHARONSERVICE_CHILD_STATE_DOWN);
		}
	}
	return TRUE;
}

METHOD(listener_t, alert, bool,
	private_android_service_t *this, ike_sa_t *ike_sa, alert_t alert,
	va_list args)
{
	bool stay_registered = TRUE;

	if (this->ike_sa == ike_sa)
	{
		switch (alert)
		{
			case ALERT_PEER_ADDR_FAILED:
				charonservice->update_status(charonservice,
											 CHARONSERVICE_LOOKUP_ERROR);
				return FALSE;

			case ALERT_PEER_AUTH_FAILED:
				charonservice->update_status(charonservice,
											 CHARONSERVICE_PEER_AUTH_ERROR);
				return FALSE;

			case ALERT_KEEP_ON_CHILD_SA_FAILURE:
			{
				uint32_t *id = malloc_thing(uint32_t);

				/* because close_ike_on_child_failure is set this is only
				 * triggered when CHILD_SA rekeying failed. reestablish it in
				 * the hope that the initial setup works again. */
				*id = ike_sa->get_unique_id(ike_sa);
				lib->processor->queue_job(lib->processor,
					(job_t*)callback_job_create_with_prio(
						(callback_job_cb_t)reestablish, id, free,
						callback_job_cancel_thread, JOB_PRIO_HIGH));
				break;
			}
			case ALERT_PEER_INIT_UNREACHABLE:
				this->lock->read_lock(this->lock);
				if (this->tunfd < 0)
				{
					uint32_t *id = malloc_thing(uint32_t);

					/* always fail if we are not able to initiate the IKE_SA
					 * initially */
					charonservice->update_status(charonservice,
											CHARONSERVICE_UNREACHABLE_ERROR);
					/* terminate the IKE_SA so no further keying tries are
					 * attempted */
					*id = ike_sa->get_unique_id(ike_sa);
					lib->processor->queue_job(lib->processor,
						(job_t*)callback_job_create_with_prio(
							(callback_job_cb_t)terminate, id, free,
							callback_job_cancel_thread, JOB_PRIO_HIGH));
					stay_registered = FALSE;
				}
				else
				{
					peer_cfg_t *peer_cfg;
					uint32_t tries, try;

					/* when reestablishing and if keyingtries is not %forever
					 * the IKE_SA is destroyed after the set number of tries,
					 * so notify the GUI */
					peer_cfg = ike_sa->get_peer_cfg(ike_sa);
					tries = peer_cfg->get_keyingtries(peer_cfg);
					try = va_arg(args, uint32_t);
					if (tries != 0 && try == tries-1)
					{
						charonservice->update_status(charonservice,
											CHARONSERVICE_UNREACHABLE_ERROR);
						stay_registered = FALSE;
					}
				}
				this->lock->unlock(this->lock);
				break;
			case ALERT_RETRANSMIT_SEND:
			{
				(void)va_arg(args, packet_t*);
				uint32_t tries = va_arg(args, uint32_t);
				uint64_t rtx_gen = voany_mobility_get_generation();
				this->lock->write_lock(this->lock);
				if (this->pending_info_valid)
				{
					this->pending_info_retransmit_gen = rtx_gen;
				}
				this->lock->unlock(this->lock);
				DBG1(DBG_DMN, "VoAny IKE retransmit #%u on gen=%llu",
					 tries, (unsigned long long)rtx_gen);
				voany_report_mobility_event(ike_sa->supports_extension(ike_sa, EXT_MOBIKE),
											VOANY_MOBILITY_RETRANSMIT,
											rtx_gen, (int)tries);
				break;
			}
			case ALERT_RETRANSMIT_SEND_TIMEOUT:
				DBG1(DBG_DMN, "VoAny IKE retransmit timeout on gen=%llu",
					 (unsigned long long)voany_mobility_get_generation());
				voany_report_mobility_event(ike_sa->supports_extension(ike_sa, EXT_MOBIKE),
											VOANY_MOBILITY_TIMEOUT,
											voany_mobility_get_generation(), 0);
				break;
			default:
				break;
		}
	}
	return stay_registered;
}

static void add_auth_cfg_pw(private_android_service_t *this,
							peer_cfg_t *peer_cfg, bool byod)
{
	identification_t *user, *id = NULL;
	auth_cfg_t *auth;
	char *username, *password, *local_id;

	auth = auth_cfg_create();
	auth->add(auth, AUTH_RULE_AUTH_CLASS, AUTH_CLASS_EAP);
	if (streq(this->settings->get_str(this->settings, "connection.type", ""), "ikev2-eap-aka"))
	{
		auth->add(auth, AUTH_RULE_EAP_TYPE, EAP_AKA);
	}
	if (byod)
	{	/* use EAP-TTLS if BYOD is enabled */
		auth->add(auth, AUTH_RULE_EAP_TYPE, EAP_TTLS);
	}
	/* in case EAP-PEAP or EAP-TTLS is used we currently accept any identity */
	auth->add(auth, AUTH_RULE_AAA_IDENTITY,
			  identification_create_from_string("%any"));

	username = this->settings->get_str(this->settings, "connection.username",
									   NULL);
	password = this->settings->get_str(this->settings, "connection.password",
									   NULL);
	local_id = this->settings->get_str(this->settings, "connection.local_id",
									   NULL);
	user = identification_create_from_string(username);
	auth->add(auth, AUTH_RULE_EAP_IDENTITY, user);
	if (local_id)
	{
		id = identification_create_from_string(local_id);
	}
	if (!id)
	{
		id = user->clone(user);
	}
	auth->add(auth, AUTH_RULE_IDENTITY, id);

	if (password)
	{
		this->creds->add_username_password(this->creds, username, password);
	}
	peer_cfg->add_auth_cfg(peer_cfg, auth, TRUE);
}

static bool add_auth_cfg_cert(private_android_service_t *this,
							  peer_cfg_t *peer_cfg)
{
	certificate_t *cert;
	identification_t *id = NULL;
	auth_cfg_t *auth;
	char *type, *local_id;

	cert = this->creds->load_user_certificate(this->creds);
	if (!cert)
	{
		return FALSE;
	}

	type = this->settings->get_str(this->settings, "connection.type", NULL);
	auth = auth_cfg_create();
	if (strpfx("ikev2-eap-tls", type))
	{
		auth->add(auth, AUTH_RULE_AUTH_CLASS, AUTH_CLASS_EAP);
		auth->add(auth, AUTH_RULE_EAP_TYPE, EAP_TLS);
		auth->add(auth, AUTH_RULE_AAA_IDENTITY,
				  identification_create_from_string("%any"));
	}
	else
	{
		auth->add(auth, AUTH_RULE_AUTH_CLASS, AUTH_CLASS_PUBKEY);
	}
	auth->add(auth, AUTH_RULE_SUBJECT_CERT, cert);

	local_id = this->settings->get_str(this->settings, "connection.local_id",
									   NULL);
	if (local_id)
	{
		id = identification_create_from_string(local_id);
	}
	if (!id)
	{
		id = cert->get_subject(cert);
		id = id->clone(id);
	}
	auth->add(auth, AUTH_RULE_IDENTITY, id);
	peer_cfg->add_auth_cfg(peer_cfg, auth, TRUE);
	return TRUE;
}

static proposal_t *parse_proposal(private_android_service_t *this,
								  protocol_id_t proto, char *opt)
{
	proposal_t *proposal = NULL;
	char *prop;

	prop = this->settings->get_str(this->settings, opt, NULL);
	if (!prop || !strlen(prop))
	{
		return NULL;
	}

	proposal = proposal_create_from_string(proto, prop);
	if (!proposal)
	{
		DBG1(DBG_CFG, "invalid %N proposal '%s', falling back to defaults",
			 protocol_id_names, proto, prop);
	}
	return proposal;
}

static job_requeue_t initiate(private_android_service_t *this)
{
	identification_t *gateway = NULL;
	ike_cfg_t *ike_cfg;
	peer_cfg_t *peer_cfg;
	child_cfg_t *child_cfg;
	traffic_selector_t *ts;
	proposal_t *proposal;
	ike_sa_t *ike_sa;
	auth_cfg_t *auth;
	ike_cfg_create_t ike = {
		.version = IKEV2,
		.local = "",
		.local_port = charon->socket->get_port(charon->socket, FALSE),
		.force_encap = TRUE,
		.fragmentation = FRAGMENTATION_YES,
	};
	peer_cfg_create_t peer = {
		/* The SOCKS5 relay keeps the IKE destination fixed at loopback; path changes
		 * are handled by rebuilding the tunnel instead of a MOBIKE exchange. */
		.options = this->settings->get_bool(this->settings, "global.socks5", FALSE)
			? OPT_NO_MOBIKE : 0,
		.cert_policy = CERT_ALWAYS_SEND,
		.unique = UNIQUE_REPLACE,
		.rekey_time = 36000, /* 10h */
		.jitter_time = 600, /* 10min */
		.over_time = 1800, /* 30min */
	};
	child_cfg_create_t child = {
		.lifetime = {
			.time = {
				.life = 9000, /* 2.5h */
				.rekey = 7200, /* 2h */
				.jitter = 300 /* 5min */
			},
		},
		.mode = MODE_TUNNEL,
		.dpd_action = ACTION_START,
		.close_action = ACTION_START,
	};
	char *type, *remote_id;

	/* only try once and notify the GUI since Android 5+ where we have a
	 * blocking TUN device */
	peer.keyingtries = 1;

	ike.remote = this->settings->get_str(this->settings, "connection.server",
										 NULL);
	ike.remote_port = this->settings->get_int(this->settings, "connection.port",
											  IKEV2_UDP_PORT);
	ike.no_certreq = !this->settings->get_bool(this->settings,
											   "connection.certreq", TRUE);
	type = this->settings->get_str(this->settings, "connection.type", NULL);
	ike_cfg = ike_cfg_create(&ike);
	proposal = parse_proposal(this, PROTO_IKE, "connection.ike_proposal");
	if (proposal)
	{
		ike_cfg->add_proposal(ike_cfg, proposal);
	}
	else
	{
		ike_cfg->add_proposal(ike_cfg, proposal_create_default(PROTO_IKE));
		ike_cfg->add_proposal(ike_cfg, proposal_create_default_aead(PROTO_IKE));
	}

	peer_cfg = peer_cfg_create("android", ike_cfg, &peer);
	peer_cfg->add_virtual_ip(peer_cfg, host_create_any(AF_INET));
	peer_cfg->add_virtual_ip(peer_cfg, host_create_any(AF_INET6));
	/* local auth config */
	if (streq("ikev2-cert", type) ||
		streq("ikev2-cert-eap", type) ||
		streq("ikev2-eap-tls", type))
	{
		if (!add_auth_cfg_cert(this, peer_cfg))
		{
			peer_cfg->destroy(peer_cfg);
			charonservice->update_status(charonservice,
										 CHARONSERVICE_CERTIFICATE_UNAVAILABLE);
			return JOB_REQUEUE_NONE;
		}
	}
	if (streq("ikev2-eap", type) || streq("ikev2-eap-aka", type) ||
		streq("ikev2-cert-eap", type) ||
		streq("ikev2-byod-eap", type))
	{
		add_auth_cfg_pw(this, peer_cfg, strpfx(type, "ikev2-byod"));
	}

	/* remote auth config */
	auth = auth_cfg_create();
	remote_id = this->settings->get_str(this->settings, "connection.remote_id",
										NULL);
	lib->settings->set_str(lib->settings, "charon.plugins.androidbridge.epdg_apn",
		streq(type, "ikev2-eap-aka") ? remote_id : NULL);
	if (streq(type, "ikev2-eap-aka"))
	{
		/* APN selects the PDN; the responder authenticates its own ePDG ID. */
		gateway = identification_create_from_string("%any");
	}
	else if (remote_id)
	{
		gateway = identification_create_from_string(remote_id);
	}
	if (!gateway || (gateway->get_type(gateway) == ID_ANY && !streq(type, "ikev2-eap-aka")))
	{
		DESTROY_IF(gateway);
		gateway = identification_create_from_string(ike.remote);
		/* only use this if remote ID was not configured explicitly */
		auth->add(auth, AUTH_RULE_IDENTITY_LOOSE, TRUE);
	}
	auth->add(auth, AUTH_RULE_IDENTITY, gateway);
	auth->add(auth, AUTH_RULE_AUTH_CLASS, streq(type, "ikev2-eap-aka") ? AUTH_CLASS_EAP : AUTH_CLASS_PUBKEY);
	if (this->settings->get_bool(this->settings, "connection.strict_revocation", FALSE))
	{
		auth->add(auth, AUTH_RULE_CRL_VALIDATION, VALIDATION_GOOD);
	}
	peer_cfg->add_auth_cfg(peer_cfg, auth, FALSE);

	child_cfg = child_cfg_create("android", &child);
	proposal = parse_proposal(this, PROTO_ESP, "connection.esp_proposal");
	if (proposal)
	{
		child_cfg->add_proposal(child_cfg, proposal);
	}
	else
	{	/* create ESP proposals with and without DH groups, let responder decide
		 * if PFS is used */
		child_cfg->add_proposal(child_cfg, proposal_create_from_string(PROTO_ESP,
								"aes256gcm16-aes128gcm16-chacha20poly1305-"
								"curve25519-ecp384-ecp521-modp3072-modp4096-ecp256-modp8192"));
		child_cfg->add_proposal(child_cfg, proposal_create_from_string(PROTO_ESP,
								"aes256-aes192-aes128-sha384-sha256-sha512-sha1-"
								"curve25519-ecp384-ecp521-modp3072-modp4096-ecp256-modp2048-"
								"modp8192"));
		child_cfg->add_proposal(child_cfg, proposal_create_from_string(PROTO_ESP,
								"aes256gcm16-aes128gcm16-chacha20poly1305"));
		child_cfg->add_proposal(child_cfg, proposal_create_from_string(PROTO_ESP,
								"aes256-aes192-aes128-sha384-sha256-sha512-sha1"));
	}
	ts = traffic_selector_create_from_cidr("0.0.0.0/0", 0, 0, 65535);
	child_cfg->add_traffic_selector(child_cfg, TRUE, ts);
	ts = traffic_selector_create_from_cidr("0.0.0.0/0", 0, 0, 65535);
	child_cfg->add_traffic_selector(child_cfg, FALSE, ts);
	ts = traffic_selector_create_from_cidr("::/0", 0, 0, 65535);
	child_cfg->add_traffic_selector(child_cfg, TRUE, ts);
	ts = traffic_selector_create_from_cidr("::/0", 0, 0, 65535);
	child_cfg->add_traffic_selector(child_cfg, FALSE, ts);
	peer_cfg->add_child_cfg(peer_cfg, child_cfg);

	/* get us an IKE_SA */
	ike_sa = charon->ike_sa_manager->checkout_by_config(charon->ike_sa_manager,
														peer_cfg);
	peer_cfg->destroy(peer_cfg);
	if (!ike_sa)
	{
		charonservice->update_status(charonservice,
									 CHARONSERVICE_GENERIC_ERROR);
		return JOB_REQUEUE_NONE;
	}

	/* store the IKE_SA so we can track its progress */
	this->ike_sa = ike_sa;

	/* get an additional reference because initiate consumes one */
	child_cfg->get_ref(child_cfg);
	if (ike_sa->initiate(ike_sa, child_cfg, NULL) != SUCCESS)
	{
		DBG1(DBG_CFG, "failed to initiate tunnel");
		charon->ike_sa_manager->checkin_and_destroy(charon->ike_sa_manager,
			ike_sa);
		return JOB_REQUEUE_NONE;
	}
	charon->ike_sa_manager->checkin(charon->ike_sa_manager, ike_sa);
	return JOB_REQUEUE_NONE;
}

METHOD(android_service_t, destroy, void,
	private_android_service_t *this)
{
	pthread_mutex_lock(&active_service_lock);
	if (active_service == this)
	{
		active_service = NULL;
	}
	pthread_mutex_unlock(&active_service_lock);
	charon->bus->remove_listener(charon->bus, &this->public.listener);
	/* make sure the tun device is actually closed */
	close_tun_device(this);
	this->dns_proxy->destroy(this->dns_proxy);
	this->lock->destroy(this->lock);
	this->settings->destroy(this->settings);
	free(this);
}

/**
 * See header
 */
android_service_t *android_service_create(android_creds_t *creds,
										  settings_t *settings)
{
	private_android_service_t *this;

	INIT(this,
		.public = {
			.listener = {
				.message = _message,
				.ike_update = _ike_update,
				.ike_rekey = _ike_rekey,
				.ike_reestablish_post = _ike_reestablish_post_redirect,
				.ike_updown = _ike_updown,
				.child_updown = _child_updown,
				.alert = _alert,
			},
			.destroy = _destroy,
		},
		.lock = rwlock_create(RWLOCK_TYPE_DEFAULT),
		.dns_proxy = android_dns_proxy_create(),
		.settings = settings,
		.creds = creds,
		.tunfd = -1,
        .userspace = settings->get_bool(settings,"global.lwip",FALSE),
		.mtu = settings->get_int(settings, "global.mtu", ANDROID_DEFAULT_MTU),
	);
	/* only allow queries for the VPN gateway */
	this->dns_proxy->add_hostname(this->dns_proxy,
			this->settings->get_str(this->settings, "connection.server", NULL));

	pthread_mutex_lock(&active_service_lock);
	active_service = this;
	pthread_mutex_unlock(&active_service_lock);

	charon->bus->add_listener(charon->bus, &this->public.listener);

	lib->processor->queue_job(lib->processor,
		(job_t*)callback_job_create((callback_job_cb_t)initiate, this,
									NULL, NULL));
	return &this->public;
}
