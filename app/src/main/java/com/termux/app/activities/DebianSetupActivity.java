package com.termux.app.activities;

import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;

import com.termux.R;
import com.termux.app.debian.DebianSetupProfileManager;
import com.termux.shared.logger.Logger;

import java.util.regex.Pattern;

/**
 * First launch setup activity for the Debian proot distribution.
 *
 * Collects the basic profile (user name, password, full name and host name) that is used to
 * provision the Debian distribution when the proot bootstrap replaces the classic Termux
 * bootstrap. The user can skip the setup, in which case a default profile is used.
 */
public class DebianSetupActivity extends AppCompatActivity {

    private static final String LOG_TAG = "DebianSetupActivity";

    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[a-z_][a-z0-9_-]{0,31}$");

    private EditText mUsername;
    private EditText mFullName;
    private EditText mHostname;
    private EditText mPassword;
    private EditText mPasswordConfirm;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_debian_setup);

        mUsername = findViewById(R.id.setup_username);
        mFullName = findViewById(R.id.setup_full_name);
        mHostname = findViewById(R.id.setup_hostname);
        mPassword = findViewById(R.id.setup_password);
        mPasswordConfirm = findViewById(R.id.setup_password_confirm);

        Button saveButton = findViewById(R.id.setup_save_button);
        Button skipButton = findViewById(R.id.setup_skip_button);

        mHostname.setText("debian");

        saveButton.setOnClickListener(v -> {
            if (validateAndSaveProfile())
                finishWithResult(true);
        });

        skipButton.setOnClickListener(v -> finishWithResult(false));

        // Finish the setup with the default profile when the user backs out, so that the
        // automatic distribution installation still continues.
        if (savedInstanceState == null) {
            // Focus the first field for convenient keyboard input.
            mUsername.requestFocus();
        }
    }

    private boolean validateAndSaveProfile() {
        String username = mUsername.getText().toString().trim();
        String fullName = mFullName.getText().toString().trim();
        String hostname = mHostname.getText().toString().trim();
        String password = mPassword.getText().toString();
        String passwordConfirm = mPasswordConfirm.getText().toString();

        if (TextUtils.isEmpty(username)) {
            mUsername.setError(getString(R.string.debian_setup_error_username_empty));
            return false;
        }
        if (!USERNAME_PATTERN.matcher(username).matches()) {
            mUsername.setError(getString(R.string.debian_setup_error_username_invalid));
            return false;
        }
        if (!TextUtils.isEmpty(hostname) && !Pattern.matches("^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$", hostname)) {
            mHostname.setError(getString(R.string.debian_setup_error_hostname_invalid));
            return false;
        }
        if (!password.equals(passwordConfirm)) {
            mPasswordConfirm.setError(getString(R.string.debian_setup_error_password_mismatch));
            return false;
        }
        if (!password.isEmpty() && password.length() < 4) {
            mPassword.setError(getString(R.string.debian_setup_error_password_too_short));
            return false;
        }

        DebianSetupProfileManager.saveProfile(this, username,
            TextUtils.isEmpty(fullName) ? null : fullName,
            TextUtils.isEmpty(hostname) ? "debian" : hostname,
            TextUtils.isEmpty(password) ? null : password);
        Logger.logInfo(LOG_TAG, "Debian setup profile saved");
        return true;
    }

    private void finishWithResult(boolean saved) {
        if (!saved && !DebianSetupProfileManager.isProfileConfigured(this)) {
            // Persist the default profile also when skipping, so the installer does not loop.
            DebianSetupProfileManager.saveProfile(this, "termux", null, "debian", null);
            Toast.makeText(this, R.string.debian_setup_skipped_message, Toast.LENGTH_SHORT).show();
        }
        setResult(RESULT_OK);
        finish();
    }

    @Override
    public void onBackPressed() {
        DebianSetupProfileManager.saveProfile(this, "termux", null, "debian", null);
        setResult(RESULT_CANCELED);
        super.onBackPressed();
    }
}
