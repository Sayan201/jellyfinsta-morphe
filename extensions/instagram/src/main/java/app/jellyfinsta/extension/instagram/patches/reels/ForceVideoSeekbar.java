/*
 * Copyright (C) 2026 Jellyfinsta / Sayan201 <https://github.com/Sayan201/jellyfinsta-morphe>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.jellyfinsta.extension.instagram.patches.reels;

import app.jellyfinsta.extension.instagram.settings.SettingsStatus;
import app.jellyfinsta.extension.instagram.utils.Pref;

@SuppressWarnings("unused")
public final class ForceVideoSeekbar {
    private ForceVideoSeekbar() {
    }

    public static boolean shouldForceSeekbar() {
        return SettingsStatus.forceVideoSeekbar && Pref.forceVideoSeekbar();
    }
}
