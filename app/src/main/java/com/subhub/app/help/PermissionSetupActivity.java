package com.subhub.app.help;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.subhub.app.R;
import com.subhub.app.appmode.AppModeManager;
import com.subhub.app.databinding.ActivityPermissionSetupBinding;
import com.subhub.app.security.ControllerEditMode;
import com.subhub.app.util.PrimaryHeader;
import com.subhub.app.util.SubHubNavigation;

/** Android retains authority over restricted settings and Accessibility consent. */
public final class PermissionSetupActivity extends AppCompatActivity {
    private static final String EXTRA_FROM_HELP = "subhub.permission_setup.from_help";
    private ActivityPermissionSetupBinding binding;
    private int availableStep = 1;

    static Intent fromHelp(Context context) {
        return new Intent(context, PermissionSetupActivity.class).putExtra(EXTRA_FROM_HELP, true);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null)
            availableStep = Math.max(1, Math.min(3, state.getInt("permission_guide_step", 1)));
        binding = ActivityPermissionSetupBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        PrimaryHeader.bindSecondary(binding.getRoot(), R.string.permission_setup_title, true);
        PrimaryHeader.backButton(binding.getRoot()).setOnClickListener(view -> finish());
        PrimaryHeader.editLockButton(binding.getRoot())
                .setOnClickListener(view -> ControllerEditMode.switchWorkspace(this, this::renderGuide));
        int[] titles = {
            R.id.permission_step_one_title,
            R.id.permission_step_two_title,
            R.id.permission_step_three_title
        };
        int[] labels = {
            R.string.permission_setup_step_one,
            R.string.permission_setup_step_two,
            R.string.permission_setup_step_three
        };
        for (int index = 0; index < titles.length; index++) {
            android.view.View title = findViewById(titles[index]);
            androidx.core.view.ViewCompat.setAccessibilityHeading(title, true);
            title.setContentDescription(
                    getString(
                            R.string.permission_setup_step_accessibility,
                            index + 1,
                            getString(labels[index])));
        }
        binding.permissionStepOneOpen.setOnClickListener(
                view -> openSettings(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), 1));
        binding.permissionStepTwoOpen.setOnClickListener(
                view ->
                        openSettings(
                                new Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:" + getPackageName())),
                                2));
        binding.permissionStepThreeOpen.setOnClickListener(
                view -> openSettings(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), 3));
    }

    @Override
    protected void onResume() {
        super.onResume();
        renderGuide();
    }

    private void renderGuide() {
        if (binding == null) return;
        ControllerEditMode.renderButton(this, PrimaryHeader.editLockButton(binding.getRoot()));
        if (getIntent().getBooleanExtra(EXTRA_FROM_HELP, false)) {
            SubHubNavigation.attachSecondary(this, binding.getRoot(), SubHubNavigation.Screen.SETTINGS);
        }
        binding.permissionStepOneOpen.setEnabled(true);
        binding.permissionStepTwoOpen.setEnabled(availableStep >= 2);
        binding.permissionStepThreeOpen.setEnabled(availableStep >= 3);
        binding.permissionSetupStatus.setText(
                new AppModeManager(this).isAccessibilityEnabled()
                        ? R.string.permission_setup_allowed
                        : R.string.permission_setup_not_allowed);
    }

    private void openSettings(Intent intent, int step) {
        if (availableStep < step) return;
        try {
            startActivity(intent);
            availableStep = Math.max(availableStep, Math.min(3, step + 1));
            renderGuide();
        } catch (ActivityNotFoundException missing) {
            Toast.makeText(this, R.string.permission_setup_settings_unavailable, Toast.LENGTH_LONG)
                    .show();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putInt("permission_guide_step", availableStep);
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onDestroy() {
        binding = null;
        super.onDestroy();
    }
}
