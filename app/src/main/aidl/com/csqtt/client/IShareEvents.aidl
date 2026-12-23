package com.csqtt.client;

import android.net.Network;

/**
 * What the helper tells csqtt («Раздать VPN», card p3-share-helper). The death of its binder is csqtt's death to the
 * helper. New calls go to the end: a helper outlives an app update.
 */
oneway interface IShareEvents {
    /** The phone's Wi-Fi hotspot as Android has it now: on or not, the devices on it, the network it goes out through. */
    void hotspot(boolean on, int devices, in @nullable Network way);

    /** How a start ended: 0, or Android's TETHER_ERROR code; -1, the call itself failed. */
    void started(int code);
}
