package com.nwt.android;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

public class ImageViewerActivity extends Activity {
    private static final int REQ_STORAGE = 4101;
    private String imagePath;
    private String imageName;
    private TextView saveButton;
    private boolean pendingSave;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final String path = getIntent().getStringExtra("path");
        String name = getIntent().getStringExtra("name");
        imagePath = path;
        imageName = name;
        Window window = getWindow();
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.BLACK);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        final ZoomImageView image = new ZoomImageView(this);
        image.setBackgroundColor(Color.BLACK);
        root.addView(image, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        final ImageView back = new ImageView(this);
        back.setImageResource(R.drawable.ic_back);
        back.setBackgroundResource(R.drawable.bg_circle_scrim);
        int pad = Util.dp(this, 9);
        back.setPadding(pad, pad, pad, pad);
        back.setContentDescription("返回");
        back.setOnClickListener(v -> finish());
        FrameLayout.LayoutParams backParams = new FrameLayout.LayoutParams(
                Util.dp(this, 42), Util.dp(this, 42), Gravity.START | Gravity.TOP);
        backParams.setMargins(Util.dp(this, 14), Util.dp(this, 14), 0, 0);
        root.addView(back, backParams);

        saveButton = new TextView(this);
        saveButton.setText("保存");
        saveButton.setTextColor(Color.WHITE);
        saveButton.setTextSize(13f);
        saveButton.setGravity(Gravity.CENTER);
        saveButton.setPadding(Util.dp(this, 14), Util.dp(this, 10), Util.dp(this, 14), Util.dp(this, 10));
        saveButton.setBackgroundResource(R.drawable.bg_circle_scrim);
        saveButton.setOnClickListener(v -> requestSave());
        FrameLayout.LayoutParams saveParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.TOP);
        saveParams.setMargins(0, Util.dp(this, 14), Util.dp(this, 14), 0);
        root.addView(saveButton, saveParams);

        final TextView caption = new TextView(this);
        caption.setTextColor(Color.WHITE);
        caption.setTextSize(13f);
        caption.setGravity(Gravity.CENTER);
        caption.setPadding(Util.dp(this, 14), Util.dp(this, 8), Util.dp(this, 14), Util.dp(this, 8));
        caption.setBackgroundDrawable(new ColorDrawable(0x66000000));
        caption.setText(TextUtils.isEmpty(name) ? "图片" : name);
        FrameLayout.LayoutParams captionParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
        captionParams.setMargins(0, 0, 0, Util.dp(this, 18));
        root.addView(caption, captionParams);
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = window.getDecorView().getWindowInsetsController();
            if (controller != null) {
                controller.setSystemBarsAppearance(0,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int top;
            int bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                top = bars.top;
                bottom = bars.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            FrameLayout.LayoutParams bp = (FrameLayout.LayoutParams) back.getLayoutParams();
            int baseMargin = Util.dp(ImageViewerActivity.this, 14);
            bp.topMargin = baseMargin + top;
            back.setLayoutParams(bp);
            FrameLayout.LayoutParams sp = (FrameLayout.LayoutParams) saveButton.getLayoutParams();
            sp.topMargin = baseMargin + top;
            saveButton.setLayoutParams(sp);
            FrameLayout.LayoutParams cp = (FrameLayout.LayoutParams) caption.getLayoutParams();
            cp.bottomMargin = Util.dp(ImageViewerActivity.this, 18) + bottom;
            caption.setLayoutParams(cp);
            return insets;
        });
        root.requestApplyInsets();
        image.setOnClickListener(v -> finish());

        if (TextUtils.isEmpty(path)) {
            Toast.makeText(this, "图片文件不存在", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        new Thread(() -> {
            final Bitmap bitmap = ImageLoader.decode(path, 2400);
            runOnUiThread(() -> {
                if (bitmap == null) {
                    Toast.makeText(ImageViewerActivity.this, "无法解码图片", Toast.LENGTH_SHORT).show();
                } else {
                    image.setImageBitmap(bitmap);
                }
            });
        }, "nwt-image-viewer").start();
    }

    private void requestSave() {
        if (!ImageExporter.hasLegacyPermission(this)) {
            pendingSave = true;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
            return;
        }
        saveImage();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_STORAGE) {
            return;
        }
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted && pendingSave) {
            pendingSave = false;
            saveImage();
        } else {
            pendingSave = false;
            Toast.makeText(this, "未授予存储权限，无法保存图片", Toast.LENGTH_SHORT).show();
        }
    }

    private void saveImage() {
        if (TextUtils.isEmpty(imagePath)) {
            Toast.makeText(this, "图片文件不存在", Toast.LENGTH_SHORT).show();
            return;
        }
        saveButton.setEnabled(false);
        saveButton.setText("保存中…");
        ImageExporter.saveAsync(this, imagePath, imageName, (success, result) -> runOnUiThread(() -> {
            saveButton.setEnabled(true);
            if (success) {
                saveButton.setText("已保存");
                Toast.makeText(ImageViewerActivity.this, "已保存到相册", Toast.LENGTH_SHORT).show();
            } else {
                saveButton.setText("保存");
                Toast.makeText(ImageViewerActivity.this, "保存失败：" + result, Toast.LENGTH_LONG).show();
            }
        }));
    }
}
