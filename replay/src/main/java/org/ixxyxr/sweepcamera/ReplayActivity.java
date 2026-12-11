package org.ixxyxr.sweepcamera;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Runs the modern Android rendering path on the same input accepted by Sweep Reference. */
public final class ReplayActivity extends Activity {
    private static final int PICK_RECORDING = 1;
    private static final String FOLDER = "Sweep Replay";
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private TextView status;
    private ProgressBar progress;
    private Button open;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        int margin = (int) (24 * getResources().getDisplayMetrics().density);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(margin + insets.getSystemWindowInsetLeft(), margin + insets.getSystemWindowInsetTop(),
                    margin + insets.getSystemWindowInsetRight(), margin + insets.getSystemWindowInsetBottom());
            return insets;
        });

        status = new TextView(this);
        status.setText("Open the same capture ZIP in Sweep Reference to compare the two outputs.");
        status.setPadding(0, 0, 0, margin);
        root.addView(status);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setVisibility(View.GONE);
        root.addView(progress);

        open = new Button(this);
        open.setAllCaps(false);
        open.setText("Open capture ZIP");
        open.setOnClickListener(button -> startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip"), PICK_RECORDING));
        root.addView(open);
        setContentView(root);
    }

    @Override protected void onActivityResult(int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        if (request == PICK_RECORDING && code == RESULT_OK && data != null && data.getData() != null) {
            replay(data.getData());
        }
    }

    private void replay(Uri uri) {
        open.setEnabled(false);
        progress.setProgress(0);
        progress.setVisibility(View.VISIBLE);
        status.setText("Rendering the panorama…");
        var context = getApplicationContext();
        worker.execute(() -> {
            Path scratch = null;
            try {
                scratch = Files.createTempDirectory(context.getCacheDir().toPath(), "replay-");
                SweepSession.Result capture;
                try (var archive = context.getContentResolver().openInputStream(uri)) {
                    if (archive == null) throw new IOException("The selected capture could not be opened.");
                    capture = ReplayInput.read(archive, scratch);
                }
                PhotoStore.save(context, capture, value -> runOnUiThread(() -> {
                    if (!isDestroyed()) progress.setProgress(value);
                }), FOLDER, "MODERN_");
                showResult("Saved the modern panorama in Pictures/" + FOLDER + ".");
            } catch (IOException | RuntimeException | LinkageError error) {
                Log.e("SweepReplay", "Replay failed", error);
                showResult(error.getMessage() == null ? "The panorama could not be rendered." : error.getMessage());
            } finally {
                if (scratch != null) SweepSession.deleteScratch(scratch);
            }
        });
    }

    private void showResult(String message) {
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            progress.setVisibility(View.GONE);
            status.setText(message);
            open.setEnabled(true);
        });
    }

    @Override protected void onDestroy() {
        worker.shutdown();
        super.onDestroy();
    }
}
