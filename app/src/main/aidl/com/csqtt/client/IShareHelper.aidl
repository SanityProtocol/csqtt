package com.csqtt.client;

import android.os.ParcelFileDescriptor;
import com.csqtt.client.IShareEvents;

/**
 * Everything the helper does («Раздать VPN», card p3-share-helper), and nothing else: no call takes a command, a path or
 * a package. It answers csqtt's uid alone. New calls go to the end: a helper outlives an app update.
 */
interface IShareHelper {
    /** The path of the APK it runs from: every update of csqtt has another. */
    String apk();

    /** Events go to [events] from now on, the hotspot as it stands first. */
    void attach(IShareEvents events);

    /** The network the hotspot is to go out through; its packets are read from what is returned. */
    ParcelFileDescriptor share(int mtu);

    /** That network is over. Called with the hotspot off. */
    void unshare();

    /** Starts the hotspot, as the system's own switch does; [band24]: on 2.4 GHz. The answer is an event. */
    void start(boolean band24);

    void stop();

    /** The hotspot's name and password; null where the phone does not give them. */
    @nullable String[] name();

    /** Once after a start: csqtt may switch debugging itself, USB debugging on, no 7-day expiry. See ShareHelper.SETTLED_*. */
    int settle();

    /** Wireless debugging off, where USB debugging holds the helper alive without it. */
    void wirelessOff();

    /** The feature is switched off: what settle changed goes back, but USB debugging, and the helper ends. */
    void forget();

    /** Starts a helper from the APK as it is installed now. */
    void succeed();

    void quit();

    /** The access point's state by Android's WIFI_AP_STATE_ numbers; -1, this phone does not say. */
    int accessPoint();

    /**
     * The computer at the cable, by its interface's name: out of what the phone shares, or back in. Its USB mode stays. False:
     * the phone did not: none does from Android 16 on.
     */
    boolean cable(String name, boolean shared);

    /** Switches the phone's USB tethering on, as the system's own switch does. False: the phone refused. */
    boolean cableOn();

    /**
     * Lends csqtt's running process the rights this one works by, so that its own child ([ShareHelper], started by csqtt) can do
     * all of the above: a cable ends the debugging's processes, and not csqtt's. They last until csqtt's process ends, or csqtt
     * gives them back itself ([ShareLoan]). [install]: the package they go by may be installed, which a phone may ask the user about.
     * See ShareHelper.LENT_*.
     */
    int lend(boolean install);

    /** «USB-модем» off and on again. By csqtt's child alone. False: nothing was switched. */
    boolean cableAgain();

    /**
     * The empty network card that stands beside [share]'s network from Android 14 on, for csqtt to hold as well: it lives on past
     * this process. Null: none was made.
     */
    @nullable ParcelFileDescriptor card();

    /**
     * For the debugging's process while csqtt's child has the work: the child's network, by its interface's name, is held here too, as
     * the child dies with csqtt. Until [unshare].
     */
    void hold(in ParcelFileDescriptor network, String name);

    /** To the same process: the child's [start] comes next. */
    void expect(boolean band24);
}
