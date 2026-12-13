/*
 * Copyright (C) 2012-2019 Tobias Brunner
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

package org.strongswan.android.logic;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkRequest;
import android.net.LinkProperties;
import android.net.NetworkCapabilities;
import android.os.Build;

import org.voany.android.net.Lwip;
import org.voany.android.net.NetworkPaths;

import java.util.LinkedList;

public class NetworkManager extends BroadcastReceiver implements Runnable
{
	private static final class Event
	{
		final boolean connected;
		final long generation;
		Event(boolean connected, long generation)
		{
			this.connected = connected;
			this.generation = generation;
		}
	}

	private final Context mContext;
	private volatile boolean mRegistered;
	private ConnectivityManager.NetworkCallback mCallback;
	private boolean mCallbackRegistered;
	private Thread mEventNotifier;
	private static volatile NetworkManager activeManager;
	/** When true, VoAnyService's NetworkPathTracker is the single owner of outer path selection. */
	public static volatile boolean externallyManaged;
	private long mFallbackGeneration;
	private Network mLastFallbackNetwork;
	private String mLastFallbackFingerprint = "";
	private final LinkedList<Event> mEvents = new LinkedList<>();

	public static void notifyPathChanged(boolean connected, long generation)
	{
		NetworkManager manager = activeManager;
		if (manager != null)
		{
			synchronized (manager)
			{
				if (manager.mRegistered)
				{
					manager.mEvents.clear();
					manager.mEvents.addLast(new Event(connected, generation));
					manager.notifyAll();
				}
			}
		}
	}

	public static void requestPathCheck()
	{
		notifyPathChanged(Lwip.underlying != null, System.nanoTime());
	}

	public NetworkManager(Context context)
	{
		mContext = context;

		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N)
		{
			mCallback = new ConnectivityManager.NetworkCallback()
			{
				@Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) { queuePathChange(null); }
				@Override public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) { queuePathChange(null); }
				@Override public void onAvailable(Network network) { queuePathChange(null); }
				@Override public void onLost(Network network) { queuePathChange(network); }
			};
		}
	}

	private void queuePathChange(Network excluded)
	{
		if (externallyManaged) return;
		ConnectivityManager cm = mContext.getSystemService(ConnectivityManager.class);
		Network selected = NetworkPaths.select(cm, excluded);
		String fp = selected == null ? "" : NetworkPaths.stableFingerprint(cm.getLinkProperties(selected));
		synchronized (this)
		{
			if (java.util.Objects.equals(selected, mLastFallbackNetwork) && fp.equals(mLastFallbackFingerprint))
			{
				return;
			}
			mLastFallbackNetwork = selected;
			mLastFallbackFingerprint = fp;
			Lwip.underlying = selected;
			mFallbackGeneration++;
			mEvents.clear();
			mEvents.addLast(new Event(selected != null, mFallbackGeneration));
			notifyAll();
		}
	}

	public void Register()
	{
		synchronized (this)
		{
			mEvents.clear();
			mRegistered = true;
		}
		activeManager = this;
		mEventNotifier = new Thread(this, "charon-netmgr");
		mEventNotifier.start();
		if (!externallyManaged)
		{
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N)
			{
				ConnectivityManager cm = mContext.getSystemService(ConnectivityManager.class);
				NetworkRequest.Builder builder = new NetworkRequest.Builder()
						.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
						.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
				cm.registerNetworkCallback(builder.build(), mCallback);
				mCallbackRegistered = true;
			}
			else
			{
				registerLegacyReceiver();
			}
		}
	}

	@SuppressWarnings("deprecation")
	private void registerLegacyReceiver()
	{
		mContext.registerReceiver(this, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
		mCallbackRegistered = true;
	}

	public void Unregister()
	{
		if (mCallbackRegistered)
		{
			mCallbackRegistered = false;
			try
			{
				if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N)
				{
					ConnectivityManager cm = mContext.getSystemService(ConnectivityManager.class);
					cm.unregisterNetworkCallback(mCallback);
				}
				else
				{
					mContext.unregisterReceiver(this);
				}
			}
			catch (Exception ignored)
			{
			}
		}
		mRegistered = false;
		if (activeManager == this) activeManager = null;
		synchronized (this)
		{
			notifyAll();
		}
		try
		{
			if (mEventNotifier != null)
			{
				mEventNotifier.join();
				mEventNotifier = null;
			}
		}
		catch (InterruptedException e)
		{
			Thread.currentThread().interrupt();
		}
	}

	public boolean isConnected()
	{
		if (externallyManaged)
		{
			return Lwip.underlying != null;
		}
		ConnectivityManager cm = (ConnectivityManager)mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
		return cm != null && NetworkPaths.select(cm, null) != null;
	}

	@Override
	public void onReceive(Context context, Intent intent)
	{
		if (externallyManaged) return;
		synchronized (this)
		{
			mFallbackGeneration++;
			mEvents.clear();
			mEvents.addLast(new Event(isConnected(), mFallbackGeneration));
			notifyAll();
		}
	}

	@Override
	public void run()
	{
		while (mRegistered)
		{
			Event event;

			synchronized (this)
			{
				try
				{
					while (mRegistered && mEvents.isEmpty())
					{
						wait();
					}
				}
				catch (InterruptedException ex)
				{
					break;
				}
				if (!mRegistered)
				{
					break;
				}
				event = mEvents.removeFirst();
			}
			/* call the native parts without holding the lock */
			networkChanged(!event.connected, event.generation);
		}
	}

	/**
	 * Notify the native parts about a network change
	 *
	 * @param disconnected true if no connection is available at the moment
	 * @param generation monotonic path generation for MOBIKE verification
	 */
	public native void networkChanged(boolean disconnected, long generation);
}
