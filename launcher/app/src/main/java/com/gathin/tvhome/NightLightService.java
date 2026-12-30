package com.gathin.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.UserManager;
import android.view.accessibility.AccessibilityEvent;

/**
 * Where {@link NightLight} lives: Android keeps this service running with any app in front, and lets it lay the tint
 * over the screen. It does nothing else. It can't see or change a button (night_light_service.xml asks for no keys and
 * no events), so turning Night light on leaves the remote as it was; {@link HomeKeyService} stays a choice of its own.
 */
public class NightLightService extends AccessibilityService {

    /** Waits for the user to unlock when Android binds this service at boot; null once Night light has it. */
    private BroadcastReceiver unlockReceiver;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        // directBootAware for the same reason as HomeKeyService: Android 11 skips a service that isn't at boot. The
        // settings and notes are in credential-protected storage, so they wait for the unlock.
        UserManager users = getSystemService(UserManager.class);
        if (users.isUserUnlocked()) {
            NightLight.attach(this);
            return;
        }
        unlockReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                unlocked();
            }
        };
        registerReceiver(unlockReceiver, new IntentFilter(Intent.ACTION_USER_UNLOCKED));
        // The unlock may have happened between the check and the registration.
        if (users.isUserUnlocked()) unlocked();
    }

    private void unlocked() {
        if (unlockReceiver == null) return;
        stopWaiting();
        NightLight.attach(this);
    }

    private void stopWaiting() {
        if (unlockReceiver == null) return;
        unregisterReceiver(unlockReceiver);
        unlockReceiver = null;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        NightLight.detach(this);
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        stopWaiting();
        NightLight.detach(this);
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }
}
