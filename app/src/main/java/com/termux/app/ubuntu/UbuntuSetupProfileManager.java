package com.termux.app.debian;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;

/**
 * Stores the basic profile (user, password, host name, ...) that the user configures on first
 * launch of the app and that is used to provision the Debian distribution.
 *
 * The password is only kept until the first boot provisioning completed, after which it lives
 * exclusively in the guest /etc/shadow.
 */
public final class DebianSetupProfileManager {

    private static final String LOG_TAG = "DebianSetupProfileManager";

    private static final String PREFERENCES_NAME = "termux_debian_setup";
    private static final String KEY_CONFIGURED = "profile_configured";
    private static final String KEY_USERNAME = "profile_username";
    private static final String KEY_FULL_NAME = "profile_full_name";
    private static final String KEY_HOSTNAME = "profile_hostname";
    private static final String KEY_PASSWORD = "profile_password";

    private DebianSetupProfileManager() {
    }

    /** The basic profile entered by the user. */
    public static final class Profile {
        @NonNull
        public final String username;
        @Nullable
        public final String fullName;
        @NonNull
        public final String hostname;
        /** Null once the first boot provisioning consumed it. */
        @Nullable
        public final String password;

        Profile(@NonNull String username, @Nullable String fullName,
                @NonNull String hostname, @Nullable String password) {
            this.username = username;
            this.fullName = fullName;
            this.hostname = hostname;
            this.password = password;
        }
    }

    @NonNull
    private static SharedPreferences getPreferences(@NonNull Context context) {
        return context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isProfileConfigured(@NonNull Context context) {
        return getPreferences(context).getBoolean(KEY_CONFIGURED, false);
    }

    @NonNull
    public static Profile getProfile(@NonNull Context context) {
        SharedPreferences preferences = getPreferences(context);
        String username = preferences.getString(KEY_USERNAME, null);
        if (username == null || username.trim().isEmpty())
            username = DebianProotConstants.DEFAULT_DEBIAN_USER;
        String hostname = preferences.getString(KEY_HOSTNAME, null);
        if (hostname == null || hostname.trim().isEmpty())
            hostname = DebianProotConstants.DEFAULT_DEBIAN_HOSTNAME;
        return new Profile(username.trim(), preferences.getString(KEY_FULL_NAME, null),
            hostname.trim(), preferences.getString(KEY_PASSWORD, null));
    }

    /** Save the profile configured by the user in the setup activity. */
    public static void saveProfile(@NonNull Context context, @NonNull String username,
                                   @Nullable String fullName, @NonNull String hostname,
                                   @Nullable String password) {
        SharedPreferences preferences = getPreferences(context);
        SharedPreferences.Editor editor = preferences.edit();
        editor.putBoolean(KEY_CONFIGURED, true);
        editor.putString(KEY_USERNAME, username);
        editor.putString(KEY_FULL_NAME, fullName);
        editor.putString(KEY_HOSTNAME, hostname);
        if (password != null && !password.isEmpty())
            editor.putString(KEY_PASSWORD, password);
        else
            editor.remove(KEY_PASSWORD);
        editor.apply();
        Logger.logDebug(LOG_TAG, "Saved Debian setup profile for user \"" + username + "\"");
    }

    /** Forget the password after the guest account has been provisioned successfully. */
    public static void clearPassword(@NonNull Context context) {
        getPreferences(context).edit().remove(KEY_PASSWORD).apply();
    }
}
