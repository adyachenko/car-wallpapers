package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.AudioManager;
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
 * The card of one wallpaper over the grid: on a frosted panel a video plays in a loop without sound, a picture is
 * shown whole (the downloaded file when it is there, else from the server); on the solid panel beside it the title,
 * size, description, tags, and the buttons: download, make it the background of Scoro UI, delete.
 */
final class Card {
    private static final String TAG = "Wallpapers";
    /** The preview is about 1200 px wide on the head unit. */
    private static final int PICTURE_WIDTH = 1250;
    private static final int TAG_CHIP = 34;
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
    private final FlowLayout tags;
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
        root.setClickable(true);
        root.setVisibility(View.GONE);

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        int gap = Ui.dp(c, 16);
        row.setPadding(gap, gap, gap, gap);
        root.addView(row, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout left = new LinearLayout(c);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setGravity(Gravity.CENTER_VERTICAL);
        left.setBackground(Ui.panel(c));
        left.setPadding(gap, gap, gap, gap);
        AspectFrame frame = new AspectFrame(c);
        frame.setBackground(Ui.round(c, Color.BLACK, 20));
        frame.setClipToOutline(true);
        videoBox = new FrameLayout(c);
        frame.addView(videoBox, match());
        picture = new ImageView(c);
        picture.setScaleType(ImageView.ScaleType.CENTER_CROP);
        frame.addView(picture, match());
        poster = new ImageView(c);
        poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
        frame.addView(poster, match());
        videoNote = Ui.medium(c, "", 14, Color.WHITE);
        videoNote.setGravity(Gravity.CENTER);
        videoNote.setMinHeight(Ui.dp(c, 30));
        videoNote.setBackground(Ui.round(c, Ui.ON_PICTURE_STRONG, 15));
        videoNote.setPadding(Ui.dp(c, 14), 0, Ui.dp(c, 14), 0);
        FrameLayout.LayoutParams noteLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        noteLp.bottomMargin = gap;
        frame.addView(videoNote, noteLp);
        left.addView(frame, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        // the preview takes whatever the text panel leaves: about 1200 of the 1760 of the window
        row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        LinearLayout right = new LinearLayout(c);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setBackground(Ui.drawer(c));
        int pad = Ui.dp(c, 20);
        right.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(Ui.dp(c, 460),
                ViewGroup.LayoutParams.MATCH_PARENT);
        rl.leftMargin = gap;
        row.addView(right, rl);

        LinearLayout top = new LinearLayout(c);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.TOP);
        title = Ui.heading(c, "");
        title.setPadding(0, Ui.dp(c, 4), Ui.dp(c, 12), 0);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ImageView close = Ui.iconButton(c, R.drawable.ic_close, "Закрыть");
        close.setOnClickListener(v -> onClose.run());
        top.addView(close, new LinearLayout.LayoutParams(Ui.dp(c, Ui.HEIGHT), Ui.dp(c, Ui.HEIGHT)));
        right.addView(top);

        meta = Ui.medium(c, "", 14, Ui.colors.dim);
        meta.setPadding(0, Ui.dp(c, 6), 0, Ui.dp(c, 14));
        right.addView(meta);

        ScrollView scroll = new ScrollView(c);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout texts = new LinearLayout(c);
        texts.setOrientation(LinearLayout.VERTICAL);
        description = Ui.text(c, "", 16, Ui.colors.text);
        description.setLineSpacing(0, 1.3f);
        texts.addView(description);
        tags = new FlowLayout(c, Ui.dp(c, 8));
        tags.setPadding(0, Ui.dp(c, 14), 0, 0);
        texts.addView(tags);
        scroll.addView(texts);
        right.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        status = Ui.medium(c, "", 14, Ui.colors.dim);
        status.setCompoundDrawablePadding(Ui.dp(c, 8));
        status.setPadding(0, Ui.dp(c, 12), 0, Ui.dp(c, 8));
        right.addView(status);
        bar = Ui.bar(c);
        right.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 8)));

        LinearLayout buttons = new LinearLayout(c);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setPadding(0, Ui.dp(c, 8), 0, 0);
        action = Ui.button(c, "Скачать", Ui.Kind.PRIMARY);
        action.setOnClickListener(v -> onAction());
        buttons.addView(action, new LinearLayout.LayoutParams(0, Ui.dp(c, Ui.HEIGHT), 1f));
        delete = Ui.button(c, "Удалить", Ui.Kind.DANGER);
        delete.setOnClickListener(v -> {
            if (item != null) {
                Downloads.delete(c, item);
            }
        });
        buttons.addView(delete, new LinearLayout.LayoutParams(0, Ui.dp(c, Ui.HEIGHT), 1f));
        // "Поставить фоном" next to "Удалить" in the narrow panel
        int side = Ui.dp(c, 12);
        action.setPadding(side, 0, side, 0);
        delete.setPadding(side, 0, side, 0);
        right.addView(buttons);
    }

    /** The status line in {@code color}: a mark of that colour, the text in it unless it says nothing special. */
    private void setStatus(int color, String text) {
        status.setText(text);
        status.setTextColor(color == Ui.colors.good ? Ui.colors.text : color);
        status.setCompoundDrawablesWithIntrinsicBounds(Ui.dot(c, color), null, null, null);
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
        tags.removeAllViews();
        for (String id : it.tags) {
            Catalog.Tag tag = catalog.tags.get(id);
            if (tag != null) {
                TextView chip = Ui.chip(c, tag.title, 14, TAG_CHIP);
                chip.setClickable(false);
                tags.addView(chip);
            }
        }
        tags.setVisibility(tags.getChildCount() > 0 ? View.VISIBLE : View.GONE);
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
        // The preview is silent: without this VideoView takes the audio focus, and the music of the car stops.
        v.setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE);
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
        bar.setVisibility(p != null ? View.VISIBLE : View.GONE);
        if (p != null) {
            bar.setIndeterminate(p.queued());
            bar.setProgress(p.percent());
            setStatus(Ui.colors.dim, p.queued() ? "В очереди на скачивание"
                    : "Скачиваем: " + p.percent() + "%  (" + Ui.size(p.done) + " из " + Ui.size(p.total) + ")");
            action.setText("Отменить");
            Ui.setUsable(c, action, true, Ui.Kind.GLASS);
            action.setVisibility(View.VISIBLE);
            delete.setVisibility(View.GONE);
            return;
        }
        delete.setVisibility(s == Local.State.DOWNLOADED || s == Local.State.OUTDATED ? View.VISIBLE : View.GONE);
        boolean scoro = Downloads.scoro();
        boolean listed = Downloads.wallpaperValue(c, item) != null;
        boolean background = Downloads.isWallpaper(c, item);
        boolean applying = Downloads.applying(item.id);
        if (!err.isEmpty()) {
            setStatus(Ui.colors.warn, err);
        } else if (s == Local.State.DOWNLOADED && background) {
            setStatus(Ui.colors.accent, "Стоит фоном. Файл: " + local().getPath());
        } else if (s == Local.State.DOWNLOADED && scoro && !listed) {
            setStatus(Ui.colors.warn, "Скачано: " + local().getPath() + ". Scoro UI эту папку не видит — поменяйте "
                    + "папку в настройках");
        } else if (s == Local.State.DOWNLOADED) {
            setStatus(Ui.colors.good, "Скачано: " + local().getPath());
        } else if (s == Local.State.OUTDATED) {
            setStatus(Ui.colors.warn, item.type == Catalog.Type.VIDEO ? "В папке другая версия ролика"
                    : "В папке другая версия картинки");
        } else {
            setStatus(Ui.colors.dim, (item.type == Catalog.Type.VIDEO ? "Будет сохранён в " : "Будет сохранена в ")
                    + Prefs.folder(c, item.type));
        }
        boolean noAction = s == Local.State.DOWNLOADED && (background || !listed || !scoro);
        ((LinearLayout.LayoutParams) delete.getLayoutParams()).leftMargin = noAction ? 0 : Ui.dp(c, 10);
        Ui.setUsable(c, action, !applying, Ui.Kind.PRIMARY);
        if (noAction) {
            action.setVisibility(View.GONE);
        } else if (s == Local.State.DOWNLOADED) {
            action.setVisibility(View.VISIBLE);
            action.setText(applying ? "Ставим фоном…" : "Поставить фоном");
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
        } else if (Downloads.state(item.id) == Local.State.DOWNLOADED) {
            Downloads.setWallpaper(c, item);
        } else {
            Downloads.download(c, catalog.url, item);
        }
    }

    Catalog catalog() {
        return catalog;
    }
}
