#ifndef VOANY_SIM_H
#define VOANY_SIM_H
#include <jni.h>
#include <stdint.h>
#include <networking/host.h>

#define VOANY_MOBILITY_CAPABILITY 0
#define VOANY_MOBILITY_PROBE_OK 1
#define VOANY_MOBILITY_VERIFIED 2
#define VOANY_MOBILITY_RETRANSMIT 3
#define VOANY_MOBILITY_TIMEOUT 4
#define VOANY_MOBILITY_NO_PATH 5
#define VOANY_MOBILITY_ENDPOINT_UPDATED 6

void voany_sim_init(JNIEnv *env);
bool voany_sim_register(bool reg);
void voany_sim_deinit(JNIEnv *env);
void voany_report_address(host_t *host, bool pcscf);
void voany_report_mobility(bool supported, bool response);
void voany_report_mobility_event(bool supported, int event_type, uint64_t generation, int detail);
void voany_mobility_set_generation(uint64_t generation);
uint64_t voany_mobility_get_generation(void);
void voany_reset_inner_addresses(void);
#endif
