package io.netbird.client.ui.about;

import android.content.Context;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import io.netbird.client.R;
import io.netbird.client.UpdateChecker;
import io.netbird.client.databinding.FragmentAboutBinding;

public class AboutFragment extends Fragment {

    private FragmentAboutBinding binding;
    private UpdateChecker.State updateState = UpdateChecker.State.unknown();
    private final UpdateChecker.StateListener updateStateListener = this::render;

    public View onCreateView(@NonNull LayoutInflater inflater,
                             ViewGroup container, Bundle savedInstanceState) {

        binding = FragmentAboutBinding.inflate(inflater, container, false);
        View root = binding.getRoot();

        // Set version info text
        try {
            String packageName = requireContext().getPackageName();
            String versionName = requireContext()
                    .getPackageManager()
                    .getPackageInfo(packageName, 0).versionName;

            binding.txtVersionString.setText(versionName);
        } catch (Exception e) {
            binding.txtVersionString.setText(R.string.about_version_unknown);
        }

        return root;
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        binding.buttonUpdate.setOnClickListener(v -> {
            if (updateState.updateAvailable) {
                UpdateChecker.startUpdate(requireActivity());
            } else {
                checkForUpdates();
            }
        });
    }

    @Override
    public void onResume() {
        super.onResume();
        // Re-read the state shared with the startup dialog and the Settings
        // hint, so a release found there is actionable here without checking
        // the network again.
        UpdateChecker.addStateListener(updateStateListener);
        render(UpdateChecker.state());
    }

    @Override
    public void onPause() {
        UpdateChecker.removeStateListener(updateStateListener);
        super.onPause();
    }

    /**
     * Bypasses the once-per-process startup check, so this always reaches the
     * network and reports the result.
     */
    private void checkForUpdates() {
        final Context context = requireContext();
        binding.txtUpdateStatus.setText(R.string.update_checking);
        binding.buttonUpdate.setEnabled(false);
        UpdateChecker.checkManually(requireActivity(), (state, release) -> {
            if (binding == null) {
                return;
            }
            if (state.status == UpdateChecker.State.UNKNOWN) {
                // A failed check leaves the previous cached state visible.
                render(UpdateChecker.state());
                Toast.makeText(context, R.string.update_check_failed, Toast.LENGTH_LONG).show();
                return;
            }
            render(state);
            Toast.makeText(context,
                    state.updateAvailable
                            ? getString(R.string.update_about_available, state.latestVersion)
                            : getString(R.string.update_about_up_to_date),
                    Toast.LENGTH_LONG).show();
        });
    }

    private void render(UpdateChecker.State state) {
        if (binding == null) {
            return;
        }
        updateState = state;
        if (state.updateAvailable) {
            binding.txtUpdateStatus.setText(
                    getString(R.string.update_about_available, state.latestVersion));
            binding.buttonUpdate.setText(R.string.update_action);
        } else if (state.status == UpdateChecker.State.UP_TO_DATE) {
            binding.txtUpdateStatus.setText(R.string.update_about_up_to_date);
            binding.buttonUpdate.setText(R.string.update_check);
        } else {
            binding.txtUpdateStatus.setText(R.string.update_about_unknown);
            binding.buttonUpdate.setText(R.string.update_check);
        }
        binding.buttonUpdate.setEnabled(true);
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        binding = null;
    }
}
