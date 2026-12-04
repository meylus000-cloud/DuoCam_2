package com.duocam.app;

import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.util.Log;

/**
 * Тиша під час запису відео: або беззвучний режим, або «Не турбувати». Для цього Android вимагає від користувача
 * один раз дати застосунку доступ до режиму «Не турбувати». Попередній стан зберігається на диск, тож якщо
 * застосунок упав під час запису, наступний запуск усе поверне як було.
 */
final class QuietMode {

    static final int OFF = 0;
    static final int SILENT = 1;
    static final int DND = 2;

    private static final String TAG = "DuoCam.Quiet";

    private final SharedPreferences prefs;

    QuietMode(Context c) {
        prefs = c.getApplicationContext().getSharedPreferences("duocam_quiet", Context.MODE_PRIVATE);
    }

    static boolean hasAccess(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm != null && nm.isNotificationPolicyAccessGranted();
    }

    /** @return true, якщо режим тиші справді ввімкнено. */
    boolean enter(Context c, int mode) {
        if (mode == OFF || !hasAccess(c)) return false;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        try {
            if (!prefs.getBoolean("active", false)) {
                prefs.edit()
                        .putBoolean("active", true)
                        .putInt("filter", nm.getCurrentInterruptionFilter())
                        .putInt("ringer", am.getRingerMode())
                        .apply();
            }
            if (mode == DND) {
                // якщо користувач уже в «Не турбувати» (будь-якого типу), нічого не чіпаємо
                if (nm.getCurrentInterruptionFilter() == NotificationManager.INTERRUPTION_FILTER_ALL) {
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY);
                }
            } else {
                am.setRingerMode(AudioManager.RINGER_MODE_SILENT);
            }
            return true;
        } catch (SecurityException | IllegalStateException e) {
            Log.w(TAG, "enter", e);
            return false;
        }
    }

    /** Повертає те, що було до запису. Безпечно викликати зайвий раз. */
    void exit(Context c) {
        if (!prefs.getBoolean("active", false)) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        int filter = prefs.getInt("filter", NotificationManager.INTERRUPTION_FILTER_UNKNOWN);
        int ringer = prefs.getInt("ringer", AudioManager.RINGER_MODE_NORMAL);
        try {
            if (hasAccess(c)) {
                am.setRingerMode(ringer);
                if (filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN) {
                    nm.setInterruptionFilter(filter);
                }
            }
        } catch (SecurityException | IllegalStateException e) {
            Log.w(TAG, "exit", e);
        }
        prefs.edit().putBoolean("active", false).apply();
    }
}
