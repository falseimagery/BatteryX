package com.batteryx;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.widget.Toast;

/** Receives {@link PackageInstaller} commit results and opens Android's native confirmation prompt when needed. */
public final class UpdateReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Updater.ACTION_INSTALL_RESULT.equals(intent.getAction())) {
            return;
        }
        Lang.init(context.getApplicationContext());
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = getConfirmIntent(intent);
            if (confirm == null) {
                Updater.clearPendingConfirm();
                Updater.cleanupCache(context);
                Toast.makeText(context, Lang.s(R.string.update_failed), Toast.LENGTH_LONG).show();
                return;
            }
            Activity act = Updater.foregroundActivity();
            if (act != null) {
                try {
                    act.startActivity(confirm);
                    return;
                } catch (Exception ignored) {
                    // Fall back to launching when an activity resumes.
                }
            }
            Updater.setPendingConfirm(confirm);
        } else if (status == PackageInstaller.STATUS_SUCCESS || status == PackageInstaller.STATUS_FAILURE_ABORTED) {
            Updater.clearPendingConfirm();
            Updater.cleanupCache(context);
        } else {
            Updater.clearPendingConfirm();
            Updater.cleanupCache(context);
            Toast.makeText(context, Lang.s(R.string.update_failed), Toast.LENGTH_LONG).show();
        }
    }

    @SuppressWarnings("deprecation")
    private static Intent getConfirmIntent(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
        }
        return intent.getParcelableExtra(Intent.EXTRA_INTENT);
    }
}
