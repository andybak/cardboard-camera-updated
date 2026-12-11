package org.ixxyxr.sweepcamera;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PanoramaActivity extends Activity {
    static final String FROM_PHOTO_PICKER = "fromPhotoPicker";

    private final ExecutorService loader = Executors.newSingleThreadExecutor();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xff000000);
        PanoramaView preview = new PanoramaView(this);
        root.addView(preview, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        Button back = control("Library");
        back.setOnClickListener(v -> finish());
        controls.addView(back);
        controls.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        Button cardboard = control("Cardboard");
        cardboard.setEnabled(false);
        controls.addView(cardboard);
        Button more = control("⋮");
        more.setContentDescription("Photo options");
        more.setEnabled(false);
        boolean fromPicker = getIntent().getBooleanExtra(FROM_PHOTO_PICKER, false);
        if (fromPicker) more.setVisibility(View.GONE);
        controls.addView(more);
        root.addView(controls, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var safe = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                        | android.view.WindowInsets.Type.displayCutout());
                controls.setPadding(safe.left, safe.top, safe.right, 0);
            }
            return insets;
        });

        TextView status = new TextView(this);
        status.setTextColor(0xffffffff);
        status.setTextSize(16);
        status.setGravity(Gravity.CENTER);
        status.setText("Opening panorama…");
        root.addView(status, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        setContentView(root);

        Uri photo = getIntent().getData();
        if (photo == null) {
            status.setText("Open a panorama from your library.");
            return;
        }
        cardboard.setOnClickListener(v -> startActivity(new Intent(this, CardboardActivity.class)
                .setData(photo).addFlags(getIntent().getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(FROM_PHOTO_PICKER, fromPicker)
                .putExtra(CardboardActivity.HEADING, preview.heading())));
        more.setOnClickListener(v -> showPhotoOptions(more, photo));
        loader.execute(() -> {
            try {
                PanoramaPhoto.Media media = PanoramaPhoto.load(this, photo, PanoramaPhoto.ViewMode.FLAT, fromPicker);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        media.left().recycle();
                        return;
                    }
                    preview.show(media.left(), media.geometry());
                    cardboard.setEnabled(CardboardActivity.isSupported());
                    status.setVisibility(View.GONE);
                    more.setEnabled(true);
                });
            } catch (IOException | SecurityException failure) {
                runOnUiThread(() -> status.setText("This panorama could not be opened."));
            }
        });
    }

    private void showPhotoOptions(View anchor, Uri photo) {
        PopupMenu options = new PopupMenu(this, anchor);
        options.getMenu().add("Share").setOnMenuItemClickListener(item -> {
            Intent share = new Intent(Intent.ACTION_SEND).setType("image/jpeg")
                    .putExtra(Intent.EXTRA_STREAM, photo).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(share, null));
            return true;
        });
        options.getMenu().add("Delete").setOnMenuItemClickListener(item -> {
            new AlertDialog.Builder(this).setMessage("Delete this panorama?")
                    .setNegativeButton("Cancel", null).setPositiveButton("Delete", (dialog, which) -> {
                        try {
                            if (getContentResolver().delete(photo, null, null) > 0) finish();
                            else android.widget.Toast.makeText(this, "This panorama could not be deleted.",
                                    android.widget.Toast.LENGTH_SHORT).show();
                        } catch (SecurityException inaccessible) {
                            android.widget.Toast.makeText(this, "This panorama could not be deleted.",
                                    android.widget.Toast.LENGTH_SHORT).show();
                        }
                    }).show();
            return true;
        });
        options.show();
    }

    @Override protected void onDestroy() {
        loader.shutdownNow();
        super.onDestroy();
    }

    private Button control(String label) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        return button;
    }
}
