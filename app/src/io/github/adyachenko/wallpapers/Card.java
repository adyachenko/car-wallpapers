package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.VideoView;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The card of one wallpaper over the grid: a video plays in a loop without sound, a picture is shown whole (the
 * downloaded file when it is there, else from the server); title, size, description, tags, and the download and
 * delete buttons.
 */
final class Card {
    private static final String TAG = "Wallpapers";
    /** The preview is about 1250 px wide on the head unit. */
    private static final int PICTURE_WIDTH = 1250;
    private static final ExecutorService PICTURES = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final Context c;
    private final Runnable onClose;
    final FrameLayout root;
    private final FrameLayout videoBox;
    private final ImageView picture;
    private final ImageView poster;
    private final TextView videoNote;
    private final TextView title;
    private final TextView meta;
    private final TextView description;
    private final TextView tags;
    private final TextView status;
    private final ProgressBar bar;
    private final TextView action;
    private final TextView delete;
    private VideoView video;
    private Catalog catalog;
    private Catalog.Item item;

    Card(Context c, Runnable onClose) {
        this.c = c;
        this.onClose = onClose;
        root = new FrameLayout(c);
        root.setBackgroundColor(Ui.BG);
        root.setClickable(true);
        root.setVisibility(View.GONE);

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        int pad = Ui.dp(c, 24);
        row.setPadding(pad, pad, pad, pad);
        root.addView(row, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout left = new LinearLayout(c);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setGravity(Gravity.CENTER_VERTICAL);
        AspectFrame frame = new AspectFrame(c);
        frame.setBackgroundColor(Color.BLACK);
        videoBox = new FrameLayout(c);
        frame.addView(videoBox, match());
        picture = new ImageView(c);
        picture.setScaleType(ImageView.ScaleType.CENTER_CROP);
        frame.addView(picture, match());
        poster = new ImageView(c);
        poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
        frame.addView(poster, match());
        videoNote = Ui.text(c, "", 18, Ui.MUTED);
        videoNote.setGravity(Gravity.CENTER);
        videoNote.setBackgroundColor(Color.argb(0x99, 0, 0, 0));
        videoNote.setPadding(pad, Ui.dp(c, 8), pad, Ui.dp(c, 8));
        FrameLayout.LayoutParams noteLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        noteLp.bottomMargin = Ui.dp(c, 12);
        frame.addView(videoNote, noteLp);
        left.addView(frame, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        // the preview takes whatever the narrow text column leaves: about 1250 of the 1760 of the window
        row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        LinearLayout right = new LinearLayout(c);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setPadding(Ui.dp(c, 24), 0, 0, 0);
        row.addView(right, new LinearLayout.LayoutParams(Ui.dp(c, 440), ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout top = new LinearLayout(c);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.TOP);
        title = Ui.heading(c, "");
        title.setTextSize(26);
        title.setPadding(0, 0, Ui.dp(c, 12), 0);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView close = Ui.button(c, "✕", false);
        close.setContentDescription("Закрыть");
        close.setMinWidth(0);
        close.setMinimumWidth(0);
        close.setPadding(0, 0, 0, 0);
        close.setOnClickListener(v -> onClose.run());
        top.addView(close, new LinearLayout.LayoutParams(Ui.dp(c, 64), Ui.dp(c, 64)));
        right.addView(top);

        meta = Ui.text(c, "", 18, Ui.MUTED);
        meta.setPadding(0, Ui.dp(c, 6), 0, Ui.dp(c, 10));
        right.addView(meta);

        ScrollView scroll = new ScrollView(c);
        LinearLayout texts = new LinearLayout(c);
        texts.setOrientation(LinearLayout.VERTICAL);
        description = Ui.text(c, "", 20, Ui.TEXT);
        description.setLineSpacing(0, 1.15f);
        texts.addView(description);
        tags = Ui.text(c, "", 18, Ui.ACCENT);
        tags.setPadding(0, Ui.dp(c, 12), 0, 0);
        texts.addView(tags);
        scroll.addView(texts);
        right.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        status = Ui.text(c, "", 18, Ui.MUTED);
        status.setPadding(0, Ui.dp(c, 8), 0, Ui.dp(c, 6));
        right.addView(status);
        bar = Ui.bar(c);
        right.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 12)));

        LinearLayout buttons = new LinearLayout(c);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setPadding(0, Ui.dp(c, 12), 0, 0);
        action = Ui.button(c, "Скачать", true);
        action.setOnClickListener(v -> onAction());
        buttons.addView(action, new LinearLayout.LayoutParams(0, Ui.dp(c, 72), 1f));
        delete = Ui.button(c, "Удалить", false);
        delete.setOnClickListener(v -> {
            if (item != null) {
                Downloads.delete(c, item);
            }
        });
        buttons.addView(delete, new LinearLayout.LayoutParams(0, Ui.dp(c, 72), 1f));
        right.addView(buttons);
    }

    private static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    boolean shown() {
        return root.getVisibility() == View.VISIBLE;
    }

    String itemId() {
        return item == null ? null : item.id;
    }

    void show(Catalog catalog, Catalog.Item it) {
        this.catalog = catalog;
        this.item = it;
        title.setText(it.title);
        StringBuilder m = new StringBuilder(it.type == Catalog.Type.VIDEO ? "Живые обои" : "Картинка");
        if (it.type == Catalog.Type.VIDEO && it.duration > 0) {
            m.append("  ·  ").append(Ui.duration(it.duration));
        }
        if (it.type == Catalog.Type.IMAGE && it.width > 0 && it.height > 0) {
            m.append("  ·  ").append(it.width).append("×").append(it.height);
        }
        m.append("  ·  ").append(Ui.size(it.size));
        meta.setText(m);
        description.setText(it.description);
        description.setVisibility(it.description.isEmpty() ? View.GONE : View.VISIBLE);
        StringBuilder t = new StringBuilder();
        for (String id : it.tags) {
            Catalog.Tag tag = catalog.tags.get(id);
            if (tag != null) {
                t.append(t.length() > 0 ? "  ·  " : "").append(tag.title);
            }
        }
        tags.setText(t);
        root.setVisibility(View.VISIBLE);
        Posters.show(c, poster, it, 1060);
        poster.setVisibility(View.VISIBLE);
        refresh();
        play();
    }

    void hide() {
        stop();
        root.setVisibility(View.GONE);
        item = null;
    }

    private File local() {
        return new File(Prefs.folder(c, item.type), item.fileName());
    }

    /** Shows a picture or plays a video: the downloaded file when the app can read it, else the one on the server. */
    private void play() {
        stop();
        if (item.type == Catalog.Type.IMAGE) {
            showPicture();
            return;
        }
        File local = local();
        boolean fromFile = Downloads.state(item.id) == Local.State.DOWNLOADED && local.canRead();
        videoNote.setText(fromFile ? "" : "Загружаем превью…");
        videoNote.setVisibility(fromFile ? View.GONE : View.VISIBLE);
        video = new VideoView(c);
        videoBox.addView(video, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        VideoView v = video;
        v.setOnPreparedListener(mp -> {
            mp.setVolume(0f, 0f);
            mp.setLooping(true);
        });
        v.setOnInfoListener((mp, what, extra) -> {
            if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START && v == video) {
                poster.setVisibility(View.GONE);
                videoNote.setVisibility(View.GONE);
            }
            return false;
        });
        v.setOnErrorListener((mp, what, extra) -> {
            if (v == video) {
                videoNote.setText("Превью не загрузилось");
                videoNote.setVisibility(View.VISIBLE);
            }
            return true;
        });
        v.setVideoURI(fromFile ? Uri.fromFile(local) : Uri.parse(item.file));
        v.start();
    }

    private void showPicture() {
        Catalog.Item it = item;
        File local = local();
        boolean fromFile = Downloads.state(it.id) == Local.State.DOWNLOADED && local.canRead();
        videoNote.setText("Загружаем картинку…");
        videoNote.setVisibility(View.VISIBLE);
        PICTURES.execute(() -> {
            Bitmap b = null;
            try {
                b = fromFile ? decode(local) : decode(Net.fetch(it.file, (int) Math.min(it.size, Integer.MAX_VALUE - 1)));
            } catch (IOException | OutOfMemoryError e) {
                Log.w(TAG, "picture " + it.id + ": " + e);
            }
            Bitmap loaded = b;
            MAIN.post(() -> {
                if (item != it) {
                    return;
                }
                if (loaded == null) {
                    videoNote.setText("Картинка не загрузилась");
                    return;
                }
                picture.setImageBitmap(loaded);
                poster.setVisibility(View.GONE);
                videoNote.setVisibility(View.GONE);
            });
        });
    }

    private static Bitmap decode(File f) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getPath(), o);
        if (o.outWidth <= 0) {
            return null;
        }
        o.inJustDecodeBounds = false;
        o.inSampleSize = Posters.sampleSize(o.outWidth, PICTURE_WIDTH);
        return BitmapFactory.decodeFile(f.getPath(), o);
    }

    private static Bitmap decode(byte[] data) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        if (o.outWidth <= 0) {
            return null;
        }
        o.inJustDecodeBounds = false;
        o.inSampleSize = Posters.sampleSize(o.outWidth, PICTURE_WIDTH);
        return BitmapFactory.decodeByteArray(data, 0, data.length, o);
    }

    private void stop() {
        picture.setImageDrawable(null);
        if (video != null) {
            video.stopPlayback();
            videoBox.removeView(video);
            video = null;
        }
    }

    void pause() {
        stop();
    }

    void resume() {
        if (shown() && item != null) {
            poster.setVisibility(View.VISIBLE);
            play();
        }
    }

    /** The status line and the buttons, after a change of downloads. */
    void refresh() {
        if (item == null) {
            return;
        }
        Downloads.Progress p = Downloads.progress(item.id);
        Local.State s = Downloads.state(item.id);
        String err = Downloads.error(item.id);
        bar.setVisibility(p != null ? View.VISIBLE : View.INVISIBLE);
        if (p != null) {
            bar.setIndeterminate(p.queued());
            bar.setProgress(p.percent());
            status.setTextColor(Ui.MUTED);
            status.setText(p.queued() ? "В очереди на скачивание"
                    : "Скачиваем: " + p.percent() + "%  (" + Ui.size(p.done) + " из " + Ui.size(p.total) + ")");
            action.setText("Отменить");
            Ui.setPrimary(c, action, false);
            delete.setVisibility(View.GONE);
            return;
        }
        delete.setVisibility(s == Local.State.DOWNLOADED || s == Local.State.OUTDATED ? View.VISIBLE : View.GONE);
        Ui.setPrimary(c, action, true);
        if (!err.isEmpty()) {
            status.setTextColor(Ui.WARN);
            status.setText(err);
        } else if (s == Local.State.DOWNLOADED) {
            status.setTextColor(Ui.GOOD);
            status.setText("Скачано: " + local().getPath());
        } else if (s == Local.State.OUTDATED) {
            status.setTextColor(Ui.WARN);
            status.setText(item.type == Catalog.Type.VIDEO ? "В папке другая версия ролика"
                    : "В папке другая версия картинки");
        } else {
            status.setTextColor(Ui.MUTED);
            status.setText((item.type == Catalog.Type.VIDEO ? "Будет сохранён в " : "Будет сохранена в ")
                    + Prefs.folder(c, item.type));
        }
        ((LinearLayout.LayoutParams) delete.getLayoutParams()).leftMargin =
                s == Local.State.DOWNLOADED ? 0 : Ui.dp(c, 12);
        if (s == Local.State.DOWNLOADED) {
            action.setVisibility(View.GONE);
        } else {
            action.setVisibility(View.VISIBLE);
            action.setText(s == Local.State.OUTDATED ? "Обновить" : err.isEmpty() ? "Скачать" : "Скачать ещё раз");
        }
    }

    private void onAction() {
        if (item == null) {
            return;
        }
        if (Downloads.progress(item.id) != null) {
            Downloads.cancel(item.id);
        } else {
            Downloads.download(c, catalog.url, item);
        }
    }

    Catalog catalog() {
        return catalog;
    }
}
