package org.ixxyxr.sweepreference;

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
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Local fixture runner for the original ARMv7 capture library. */
public final class ReferenceActivity extends Activity {
    private static final int PICK = 1;
    private static final int SAVE = 2;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private TextView status;
    private ProgressBar progress;
    private Button open;
    private Button save;
    private Path result;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int margin = (int) (24 * getResources().getDisplayMetrics().density);
        root.setPadding(margin, margin, margin, margin);
        TextView title = new TextView(this);
        title.setText("Sweep Reference");
        title.setTextSize(24);
        root.addView(title);
        status = new TextView(this);
        status.setText("Open a capture ZIP to render it with the original Cardboard Camera engine.");
        status.setPadding(0, margin, 0, margin);
        root.addView(status);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setVisibility(View.GONE);
        root.addView(progress);
        open = new Button(this);
        open.setAllCaps(false);
        open.setText("Open capture ZIP");
        open.setOnClickListener(v -> startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip"), PICK));
        root.addView(open);
        save = new Button(this);
        save.setAllCaps(false);
        save.setText("Save reference result");
        save.setEnabled(false);
        save.setOnClickListener(v -> startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
                .putExtra(Intent.EXTRA_TITLE, "sweep-reference-result.zip"), SAVE));
        root.addView(save);
        setContentView(root);
    }

    @Override protected void onActivityResult(int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        if (code != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        if (request == PICK) {
            replay(data.getData());
        } else if (request == SAVE && result != null) {
            saveResult(data.getData(), result);
        }
    }

    private void replay(Uri uri) {
        open.setEnabled(false);
        save.setEnabled(false);
        status.setText("Rendering the reference sweep…");
        progress.setProgress(0);
        progress.setVisibility(View.VISIBLE);
        Path previousResult = result;
        result = null;
        worker.execute(() -> {
            Path scratch = null;
            try {
                if (previousResult != null) {
                    erase(previousResult.getParent());
                }
                scratch = Files.createTempDirectory(getCacheDir().toPath(), "reference-");
                ReplayBundle bundle;
                try (InputStream archive = getContentResolver().openInputStream(uri)) {
                    if (archive == null) {
                        throw new IOException("The selected archive could not be opened.");
                    }
                    bundle = ReplayBundle.extract(archive, scratch);
                }
                Path finished = LegacyReplay.run(bundle, value ->
                        runOnUiThread(() -> progress.setProgress(value)));
                runOnUiThread(() -> {
                    if (isDestroyed()) {
                        erase(finished.getParent());
                    } else {
                        result = finished;
                        finish("Reference panorama rendered. Save the result to compare the two eyes.");
                    }
                });
            } catch (IOException | RuntimeException | LinkageError | InterruptedException error) {
                erase(scratch);
                failed(error);
            }
        });
    }

    private void saveResult(Uri uri, Path file) {
        open.setEnabled(false);
        save.setEnabled(false);
        worker.execute(() -> {
            try (InputStream input = Files.newInputStream(file);
                 OutputStream output = getContentResolver().openOutputStream(uri, "w")) {
                if (output == null) {
                    throw new IOException("Could not open the export location.");
                }
                ReplayBundle.copy(input, output);
                output.flush();
                runOnUiThread(() -> finish("Reference ZIP saved."));
            } catch (IOException | RuntimeException error) {
                failed(error);
            }
        });
    }

    private void failed(Throwable error) {
        Log.e("SweepReference", "Replay failed", error);
        runOnUiThread(() -> finish(error.getMessage() == null ? "The reference replay failed." : error.getMessage()));
    }

    private void finish(String message) {
        if (!isDestroyed()) {
            progress.setVisibility(View.GONE);
            status.setText(message);
            open.setEnabled(true);
            save.setEnabled(result != null);
        }
    }

    private static void erase(Path directory) {
        if (directory == null) {
            return;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path item : files) {
                Files.deleteIfExists(item);
            }
        } catch (IOException ignored) {
            return;
        }
        try {
            Files.deleteIfExists(directory);
        } catch (IOException ignored) {
            // Android can reclaim anything left in the test application's cache.
        }
    }

    @Override protected void onDestroy() {
        Path saved = result;
        if (saved != null) {
            worker.execute(() -> erase(saved.getParent()));
        }
        worker.shutdown();
        super.onDestroy();
    }
}
