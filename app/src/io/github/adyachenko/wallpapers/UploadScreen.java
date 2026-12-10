package io.github.adyachenko.wallpapers;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * "Upload" over the grid: the videos and pictures of the head unit from the media store on the left (the head unit
 * may have no system picker), newest first; on the right the chosen one with a title and tags from the catalog,
 * "send" with progress and cancel, and "my uploads" with their statuses (docs/API.md).
 */
final class UploadScreen {
    private static final String TAG = "Wallpapers";
    private static final int COLUMNS = 4;
    private static final int CHIP = 44;
    private static final int MEDIA_LIMIT = 400;
    private static final long PROGRESS_EVERY_MS = 250;

    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private static final ExecutorService THUMBS = Executors.newFixedThreadPool(2);
    private static final ExecutorService SEND = Executors.newSingleThreadExecutor();
    private static final LruCache<Long, Bitmap> THUMB_CACHE =
            new LruCache<Long, Bitmap>((int) Math.min(Runtime.getRuntime().maxMemory() / 10, 16L * 1024 * 1024)) {
                @Override
                protected int sizeOf(Long key, Bitmap b) {
                    return b.getByteCount();
                }
            };

    private final Context c;
    private final Runnable onClose;
    private final Handler main = new Handler(Looper.getMainLooper());
    final FrameLayout root;

    private final GridView grid;
    private final TextView gridNote;
    private final MediaAdapter adapter = new MediaAdapter();
    private List<Media> media = Collections.emptyList();

    private final LinearLayout form;
    /** Status, progress and "send"/"cancel" under the scrolled form: always in view while a file is chosen. */
    private final LinearLayout actions;
    private final TextView hint;
    /** "From a phone": the QR of the catalog site, beside the hint while nothing is chosen. */
    private final LinearLayout phone;
    private final FrameLayout phoneCode;
    private String phoneFor;
    private final TextView done;
    private final TextView fileName;
    private final TextView fileInfo;
    private final TextView problems;
    private final EditText title;
    private final TextView tagsLabel;
    private final FlowLayout tagFlow;
    private final TextView status;
    private final ProgressBar bar;
    private final TextView send;
    private final LinearLayout mine;
    private final TextView mineNote;

    private Catalog catalog;
    private Media chosen;
    private final Set<String> chosenTags = new LinkedHashSet<>();
    private boolean sending;
    private AtomicBoolean cancel = new AtomicBoolean();

    UploadScreen(Context c, Runnable onClose) {
        this.c = c;
        this.onClose = onClose;
        root = new FrameLayout(c);
        root.setClickable(true);
        root.setVisibility(View.GONE);

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        int gap = dp(16);
        row.setPadding(gap, gap, gap, gap);
        root.addView(row, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout left = new LinearLayout(c);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setBackground(Ui.panel(c));
        left.setPadding(dp(14), dp(14), dp(14), 0);
        TextView pick = Ui.label(c, "Видео и картинки на магнитоле, сначала новые");
        pick.setPadding(dp(4), dp(2), 0, dp(12));
        left.addView(pick);
        FrameLayout gridBox = new FrameLayout(c);
        grid = new GridView(c);
        grid.setNumColumns(COLUMNS);
        grid.setHorizontalSpacing(dp(10));
        grid.setVerticalSpacing(dp(10));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setSelector(Ui.color(Color.TRANSPARENT));
        grid.setCacheColorHint(Color.TRANSPARENT);
        grid.setVerticalScrollBarEnabled(false);
        grid.setClipToPadding(false);
        grid.setPadding(0, 0, 0, dp(14));
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((parent, view, position, id) -> choose(media.get(position)));
        gridBox.addView(grid);
        gridNote = Ui.text(c, "", 18, Ui.colors.dim);
        gridNote.setGravity(Gravity.CENTER);
        gridBox.addView(gridNote, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        left.addView(gridBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        row.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        LinearLayout right = new LinearLayout(c);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setBackground(Ui.drawer(c));
        right.setPadding(dp(20), dp(20), dp(20), dp(20));
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(dp(520), ViewGroup.LayoutParams.MATCH_PARENT);
        rl.leftMargin = gap;
        row.addView(right, rl);

        LinearLayout top = new LinearLayout(c);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = Ui.heading(c, "Загрузить заставку");
        top.addView(heading, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ImageView close = Ui.iconButton(c, R.drawable.ic_close, "Закрыть");
        close.setOnClickListener(v -> onClose.run());
        top.addView(close, new LinearLayout.LayoutParams(dp(Ui.HEIGHT), dp(Ui.HEIGHT)));
        right.addView(top);

        ScrollView scroll = new ScrollView(c);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(0, dp(10), 0, dp(16));
        scroll.addView(col);
        right.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        done = Ui.medium(c, "", 16, Ui.colors.good);
        done.setPadding(0, 0, 0, dp(8));
        done.setVisibility(View.GONE);
        col.addView(done);
        hint = Ui.text(c, "Выберите слева видео или картинку. Заставка уйдёт на проверку владельцу каталога, после "
                + "одобрения она появится в каталоге у всех.\nВидео — mp4 или mov до 5 минут, 100 МБ и кадра 1920×1080, "
                + "картинка — jpeg, png или webp до 15 МБ. Кадр приводится к 1920×720 с обрезкой по центру.", 16,
                Ui.colors.dim);
        hint.setLineSpacing(0, 1.25f);
        col.addView(hint);
        phone = new LinearLayout(c);
        phone.setOrientation(LinearLayout.HORIZONTAL);
        phone.setGravity(Gravity.CENTER_VERTICAL);
        phone.setBackground(Ui.outlined(c, Ui.colors.glass, Ui.colors.stroke, Ui.CONTROL));
        phone.setPadding(dp(14), dp(14), dp(14), dp(14));
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        pl.topMargin = dp(16);
        col.addView(phone, pl);
        phoneCode = new FrameLayout(c);
        phone.addView(phoneCode, new LinearLayout.LayoutParams(dp(150), dp(150)));
        LinearLayout phoneText = new LinearLayout(c);
        phoneText.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams ptl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ptl.leftMargin = dp(16);
        phone.addView(phoneText, ptl);
        phoneText.addView(Ui.medium(c, "С телефона", 18, Ui.colors.text));
        TextView phoneAbout = Ui.text(c, "Наведите камеру на код: на сайте каталога можно загрузить заставку прямо "
                + "с телефона.", 15, Ui.colors.dim);
        phoneAbout.setLineSpacing(0, 1.2f);
        phoneAbout.setPadding(0, dp(6), 0, 0);
        phoneText.addView(phoneAbout);

        form = new LinearLayout(c);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setVisibility(View.GONE);
        col.addView(form);
        fileName = Ui.medium(c, "", 18, Ui.colors.text);
        fileName.setSingleLine(true);
        fileName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        form.addView(fileName);
        fileInfo = Ui.medium(c, "", 14, Ui.colors.dim);
        fileInfo.setPadding(0, dp(6), 0, 0);
        form.addView(fileInfo);
        problems = Ui.text(c, "", 14, Ui.colors.warn);
        problems.setPadding(0, dp(8), 0, 0);
        form.addView(problems);

        form.addView(label("Название"));
        title = new EditText(c);
        title.setSingleLine(true);
        title.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        title.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        title.setFilters(new InputFilter[] {new InputFilter.LengthFilter(Api.TITLE_MAX)});
        title.setHint("Например: Двор зимним вечером");
        Ui.field(c, title);
        title.setOnEditorActionListener((v, action, event) -> {
            hideKeyboard();
            return true;
        });
        form.addView(title, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(Ui.HEIGHT)));
        tagsLabel = label("Теги — необязательно");
        form.addView(tagsLabel);
        tagFlow = new FlowLayout(c, dp(8));
        form.addView(tagFlow);

        actions = new LinearLayout(c);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setPadding(0, dp(4), 0, 0);
        actions.setVisibility(View.GONE);
        right.addView(actions);
        status = Ui.medium(c, "", 14, Ui.colors.dim);
        status.setPadding(0, dp(4), 0, dp(8));
        status.setVisibility(View.GONE);
        actions.addView(status);
        bar = Ui.bar(c);
        bar.setVisibility(View.GONE);
        actions.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)));
        send = Ui.button(c, "Отправить", Ui.Kind.PRIMARY);
        send.setOnClickListener(v -> onSend());
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                dp(Ui.HEIGHT));
        sl.topMargin = dp(8);
        actions.addView(send, sl);

        LinearLayout mineTop = new LinearLayout(c);
        mineTop.setOrientation(LinearLayout.HORIZONTAL);
        mineTop.setGravity(Gravity.CENTER_VERTICAL);
        mineTop.setPadding(0, dp(24), 0, dp(10));
        TextView mineHeading = Ui.medium(c, "Мои загрузки", 18, Ui.colors.text);
        mineTop.addView(mineHeading, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView refresh = Ui.button(c, "Обновить", Ui.Kind.GLASS);
        refresh.setOnClickListener(v -> loadMine());
        mineTop.addView(refresh, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(Ui.HEIGHT)));
        col.addView(mineTop);
        mineNote = Ui.text(c, "", 16, Ui.colors.dim);
        col.addView(mineNote);
        mine = new LinearLayout(c);
        mine.setOrientation(LinearLayout.VERTICAL);
        col.addView(mine);
    }

    /** The line over "send": hidden while empty, so the form keeps the room. */
    private void setStatus(int color, String text) {
        status.setTextColor(color);
        status.setText(text);
        status.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private TextView label(String s) {
        TextView t = Ui.label(c, s);
        t.setPadding(dp(2), dp(18), 0, dp(8));
        return t;
    }

    private int dp(float v) {
        return Ui.dp(c, v);
    }

    boolean sending() {
        return sending;
    }

    boolean shown() {
        return root.getVisibility() == View.VISIBLE;
    }

    /** {@code catalog}: its tags to choose from and its address; null before the first catalog. */
    void show(Catalog catalog) {
        this.catalog = catalog;
        chosenTags.retainAll(catalog == null ? Collections.<String>emptySet() : catalog.tags.keySet());
        root.setVisibility(View.VISIBLE);
        loadMedia(true);
        loadMine();
        render();
    }

    /** Closing forgets the choice, unless a file is still being sent: the next opening starts afresh. */
    void hide() {
        hideKeyboard();
        root.setVisibility(View.GONE);
        if (!sending) {
            chosen = null;
            chosenTags.clear();
            title.setText("");
            setStatus(Ui.colors.dim, "");
            done.setVisibility(View.GONE);
        }
    }

    void back() {
        hide();
    }

    void pause() {
        hideKeyboard();
    }

    void resume() {
        if (shown()) {
            loadMedia(false);
        }
    }

    void permissionsChanged() {
        if (shown()) {
            loadMedia(false);
        }
    }

    private String catalogUrl() {
        return catalog != null ? catalog.url : Prefs.catalogUrl(c);
    }

    private void hideKeyboard() {
        InputMethodManager im = (InputMethodManager) c.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (im != null) {
            im.hideSoftInputFromWindow(root.getWindowToken(), 0);
        }
    }

    // ---- the files of the head unit ----

    /** {@code ask}: request the permission when it is missing (on opening the screen only, not in a loop). */
    private void loadMedia(boolean ask) {
        if (c.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            media = Collections.emptyList();
            adapter.notifyDataSetChanged();
            gridNote.setText("Нет разрешения на чтение памяти: разрешите его в окне Android и откройте экран снова");
            gridNote.setVisibility(View.VISIBLE);
            if (ask && c instanceof Activity) {
                ((Activity) c).requestPermissions(new String[] {Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
            }
            return;
        }
        if (media.isEmpty()) {
            gridNote.setText("Ищем видео и картинки…");
            gridNote.setVisibility(View.VISIBLE);
        }
        ContentResolver cr = c.getContentResolver();
        WORK.execute(() -> {
            List<Media> found;
            String error = "";
            try {
                found = Media.newestFirst(query(cr, true), query(cr, false), MEDIA_LIMIT);
            } catch (RuntimeException e) {
                Log.w(TAG, "media store: " + e);
                found = Collections.emptyList();
                error = "Не удалось прочитать список файлов: " + e.getMessage();
            }
            List<Media> list = found;
            String why = error;
            main.post(() -> {
                media = list;
                adapter.notifyDataSetChanged();
                if (chosen != null && !contains(list, chosen) && !sending) {
                    choose(null);
                }
                gridNote.setText(!why.isEmpty() ? why : "На магнитоле нет видео и картинок");
                gridNote.setVisibility(list.isEmpty() ? View.VISIBLE : View.GONE);
            });
        });
    }

    private static boolean contains(List<Media> list, Media m) {
        for (Media x : list) {
            if (x.id == m.id && x.video == m.video) {
                return true;
            }
        }
        return false;
    }

    private static Uri base(boolean video) {
        return video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    }

    /** Newest first, at most MEDIA_LIMIT. */
    private static List<Media> query(ContentResolver cr, boolean video) {
        List<String> cols = new ArrayList<>();
        Collections.addAll(cols, MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT);
        if (video) {
            cols.add(MediaStore.Video.VideoColumns.DURATION);
        }
        List<Media> out = new ArrayList<>();
        try (Cursor q = cr.query(base(video), cols.toArray(new String[0]), MediaStore.MediaColumns.SIZE + " > 0",
                null, MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
            if (q == null) {
                return out;
            }
            while (q.moveToNext() && out.size() < MEDIA_LIMIT) {
                String name = q.getString(1);
                String mime = q.getString(2);
                out.add(new Media(q.getLong(0), video, name == null ? "" : name, mime == null ? "" : mime,
                        q.getLong(3), q.getLong(4), video ? q.getLong(7) / 1000.0 : 0, q.getInt(5), q.getInt(6)));
            }
        }
        return out;
    }

    /** A thumbnail of the media store (it makes one when it has none). */
    @SuppressWarnings("deprecation")
    private static Bitmap thumbnail(ContentResolver cr, Media m) {
        return m.video
                ? MediaStore.Video.Thumbnails.getThumbnail(cr, m.id, MediaStore.Video.Thumbnails.MINI_KIND, null)
                : MediaStore.Images.Thumbnails.getThumbnail(cr, m.id, MediaStore.Images.Thumbnails.MINI_KIND, null);
    }

    private void showThumb(ImageView view, Media m) {
        long key = m.video ? m.id : -m.id - 1;
        view.setTag(key);
        Bitmap b = THUMB_CACHE.get(key);
        view.setImageBitmap(b);
        if (b != null) {
            return;
        }
        ContentResolver cr = c.getContentResolver();
        THUMBS.execute(() -> {
            Bitmap t;
            try {
                t = thumbnail(cr, m);
            } catch (RuntimeException e) {
                Log.w(TAG, "thumbnail " + m.name + ": " + e);
                return;
            }
            if (t == null) {
                return;
            }
            THUMB_CACHE.put(key, t);
            main.post(() -> {
                if (Long.valueOf(key).equals(view.getTag())) {
                    view.setImageBitmap(t);
                }
            });
        });
    }

    /** "Видео · 45 с · 12,3 МБ · 1920×1080". */
    private static String info(Media m) {
        StringBuilder s = new StringBuilder(m.video ? "Видео" : "Картинка");
        if (m.video && m.seconds > 0) {
            s.append("  ·  ").append(Ui.duration(m.seconds));
        }
        s.append("  ·  ").append(Ui.size(m.size));
        if (m.width > 0 && m.height > 0) {
            s.append("  ·  ").append(m.width).append("×").append(m.height);
        }
        return s.toString();
    }

    // ---- the form ----

    private void choose(Media m) {
        if (sending) {
            return;
        }
        chosen = m;
        if (m != null) {
            done.setVisibility(View.GONE);
            setStatus(Ui.colors.dim, "");
        }
        render();
    }

    private void render() {
        adapter.notifyDataSetChanged();
        hint.setVisibility(chosen == null ? View.VISIBLE : View.GONE);
        phone.setVisibility(chosen == null ? View.VISIBLE : View.GONE);
        String site = Qr.site(c);
        if (chosen == null && !site.equals(phoneFor)) {
            phoneCode.removeAllViews();
            phoneCode.addView(Qr.view(c, site), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            phoneFor = site;
        }
        form.setVisibility(chosen == null ? View.GONE : View.VISIBLE);
        actions.setVisibility(chosen == null ? View.GONE : View.VISIBLE);
        renderTags();
        if (chosen == null) {
            return;
        }
        fileName.setText(chosen.name.isEmpty() ? "Без имени" : chosen.name);
        fileInfo.setText(info(chosen));
        List<String> why = chosen.problems();
        problems.setText(TextUtils.join("\n", why));
        problems.setVisibility(why.isEmpty() ? View.GONE : View.VISIBLE);
        title.setEnabled(!sending);
        bar.setVisibility(sending ? View.VISIBLE : View.GONE);
        if (sending) {
            send.setText("Отменить");
            Ui.setUsable(c, send, true, Ui.Kind.GLASS);
        } else {
            send.setText("Отправить");
            Ui.setUsable(c, send, why.isEmpty(), Ui.Kind.PRIMARY);
        }
    }

    /** The tags of the catalog as chips, by group. */
    private void renderTags() {
        tagFlow.removeAllViews();
        boolean any = catalog != null && !catalog.tags.isEmpty();
        tagsLabel.setVisibility(any ? View.VISIBLE : View.GONE);
        if (!any) {
            return;
        }
        for (Catalog.TagGroup g : catalog.groups) {
            for (Catalog.Tag tag : g.tags) {
                boolean on = chosenTags.contains(tag.id);
                TextView chip = Ui.chip(c, tag.title, 16, CHIP);
                Ui.setChip(c, chip, on, !sending, CHIP);
                chip.setOnClickListener(v -> {
                    if (!chosenTags.remove(tag.id)) {
                        chosenTags.add(tag.id);
                    }
                    renderTags();
                });
                tagFlow.addView(chip);
            }
        }
    }

    private void onSend() {
        if (sending) {
            cancel.set(true);
            setStatus(Ui.colors.dim, "Отменяем…");
            return;
        }
        Media m = chosen;
        if (m == null || !m.problems().isEmpty()) {
            return;
        }
        String name = title.getText().toString().trim();
        String bad = Api.titleProblem(name);
        if (bad != null) {
            setStatus(Ui.colors.warn, bad);
            title.requestFocus();
            return;
        }
        String url;
        try {
            url = Api.uploadUrl(catalogUrl(), Prefs.client(c), name, new ArrayList<>(chosenTags), m.name);
        } catch (IllegalArgumentException e) {
            setStatus(Ui.colors.warn, "Неверный адрес каталога: " + e.getMessage());
            return;
        }
        hideKeyboard();
        sending = true;
        AtomicBoolean stop = new AtomicBoolean();
        cancel = stop;
        bar.setIndeterminate(false);
        bar.setProgress(0);
        setStatus(Ui.colors.dim, "Отправляем…");
        render();
        Uri uri = ContentUris.withAppendedId(base(m.video), m.id);
        ContentResolver cr = c.getContentResolver();
        SEND.execute(() -> {
            String error = null;
            boolean cancelled = false;
            try (ParcelFileDescriptor fd = cr.openFileDescriptor(uri, "r")) {
                if (fd == null) {
                    throw new IOException("файл не открылся");
                }
                long size = fd.getStatSize();
                if (size <= 0) {
                    throw new IOException("размер файла неизвестен");
                }
                try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd.dup())) {
                    Api.upload(url, m.mime, in, size, new Api.Progress() {
                        private long last;

                        @Override
                        public void sent(long sent, long total) {
                            long now = System.currentTimeMillis();
                            if (now - last < PROGRESS_EVERY_MS && sent < total) {
                                return;
                            }
                            last = now;
                            main.post(() -> progress(stop, sent, total));
                        }

                        @Override
                        public boolean cancelled() {
                            return stop.get();
                        }
                    });
                }
            } catch (Api.Cancelled e) {
                cancelled = true;
            } catch (Api.Refused e) {
                error = e.getMessage();
            } catch (IOException | SecurityException e) {
                Log.w(TAG, "upload " + m.name + ": " + e);
                error = e instanceof IOException ? Net.message((IOException) e) : "нет доступа к файлу";
            }
            String why = error;
            boolean stopped = cancelled;
            main.post(() -> finished(m, name, why, stopped));
        });
    }

    private void progress(AtomicBoolean of, long sent, long total) {
        if (!sending || of != cancel || of.get()) {
            return;
        }
        int percent = (int) Math.min(100, sent * 100 / Math.max(1, total));
        bar.setProgress(percent);
        status.setText(sent < total ? "Отправляем: " + percent + "%  (" + Ui.size(sent) + " из " + Ui.size(total) + ")"
                : "Файл отправлен, сервер проверяет его…");
    }

    private void finished(Media m, String name, String error, boolean cancelled) {
        sending = false;
        if (cancelled) {
            setStatus(Ui.colors.dim, "Отправка отменена");
        } else if (error != null) {
            setStatus(Ui.colors.warn, "Не отправилось: " + error);
        } else {
            chosen = null;
            title.setText("");
            chosenTags.clear();
            done.setText("«" + name + "» отправлена на проверку. Статус — в «Моих загрузках» ниже.");
            done.setVisibility(View.VISIBLE);
            loadMine();
        }
        render();
    }

    // ---- my uploads ----

    private void loadMine() {
        String url = catalogUrl();
        String client = Prefs.client(c);
        mineNote.setText("Загружаем…");
        mineNote.setTextColor(Ui.colors.dim);
        mineNote.setVisibility(View.VISIBLE);
        WORK.execute(() -> {
            List<Api.Upload> list = null;
            String error = "";
            try {
                list = Api.uploads(url, client);
            } catch (IOException e) {
                error = e instanceof Api.Refused ? e.getMessage() : Net.message(e);
            } catch (IllegalArgumentException e) {
                error = "неверный адрес каталога";
            }
            List<Api.Upload> got = list;
            String why = error;
            main.post(() -> showMine(got, why));
        });
    }

    private void showMine(List<Api.Upload> list, String error) {
        if (list == null) {
            mineNote.setText("Не загрузились: " + error);
            mineNote.setTextColor(Ui.colors.warn);
            return;
        }
        mine.removeAllViews();
        mineNote.setText("Пока ничего не отправлено");
        mineNote.setVisibility(list.isEmpty() ? View.VISIBLE : View.GONE);
        for (Api.Upload u : list) {
            LinearLayout r = new LinearLayout(c);
            r.setOrientation(LinearLayout.VERTICAL);
            r.setPadding(dp(16), dp(12), dp(16), dp(12));
            r.setBackground(Ui.outlined(c, Ui.colors.glass, Ui.colors.stroke, Ui.CONTROL));
            TextView t = Ui.text(c, u.title.isEmpty() ? "Без названия" : u.title, 16, Ui.colors.text);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            r.addView(t);
            String kind = "video".equals(u.type) ? "видео" : "image".equals(u.type) ? "картинка" : "";
            String when = Api.when(u.created, TimeZone.getDefault());
            TextView meta = Ui.medium(c, (kind.isEmpty() ? "" : kind + "  ·  ") + when, 14, Ui.colors.dim);
            meta.setPadding(0, dp(2), 0, 0);
            r.addView(meta);
            TextView s = Ui.medium(c, u.statusText(), 14, statusColor(u.status));
            s.setPadding(0, dp(4), 0, 0);
            r.addView(s);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(8);
            mine.addView(r, lp);
        }
    }

    private static int statusColor(String status) {
        switch (status) {
            case "approved":
                return Ui.colors.good;
            case "rejected":
            case "failed":
                return Ui.colors.warn;
            default:
                return Ui.colors.accent;
        }
    }

    // ---- grid ----

    private final class MediaAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return media.size();
        }

        @Override
        public Object getItem(int position) {
            return media.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convert, ViewGroup parent) {
            Cell cell = convert == null ? new Cell() : (Cell) convert.getTag();
            cell.bind(media.get(position));
            return cell.root;
        }
    }

    /** A thumbnail with the length of a video and the file name; the chosen one framed in the accent. */
    private final class Cell {
        final LinearLayout root = new LinearLayout(c);
        final ImageView image = new ImageView(c);
        final TextView length = Ui.medium(c, "", 14, Color.WHITE);
        final TextView name = Ui.text(c, "", 14, Ui.colors.dim);

        Cell() {
            root.setOrientation(LinearLayout.VERTICAL);
            root.setTag(this);
            root.setPadding(dp(6), dp(6), dp(6), dp(8));
            FrameLayout frame = new FrameLayout(c);
            frame.setBackground(Ui.round(c, Ui.colors.placeholder, Ui.POSTER));
            frame.setClipToOutline(true);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            frame.addView(image, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            length.setGravity(Gravity.CENTER);
            length.setMinHeight(dp(26));
            length.setBackground(Ui.round(c, Ui.ON_PICTURE_STRONG, 13));
            length.setPadding(dp(10), 0, dp(10), 0);
            FrameLayout.LayoutParams ll = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END);
            ll.rightMargin = dp(8);
            ll.bottomMargin = dp(8);
            frame.addView(length, ll);
            root.addView(frame, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(140)));
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            name.setPadding(dp(4), dp(8), dp(4), 0);
            root.addView(name);
        }

        void bind(Media m) {
            showThumb(image, m);
            name.setText(m.name);
            length.setText(m.video ? (m.seconds > 0 ? Ui.duration(m.seconds) : "видео") : "картинка");
            boolean on = chosen != null && chosen.id == m.id && chosen.video == m.video;
            root.setBackground(on ? Ui.outlined(c, Ui.alpha(Ui.colors.accent, 0.22f), Ui.colors.accent, 20)
                    : Ui.pressable(Ui.round(c, Color.TRANSPARENT, 20), Ui.round(c, Ui.colors.placeholder, 20)));
        }
    }
}
