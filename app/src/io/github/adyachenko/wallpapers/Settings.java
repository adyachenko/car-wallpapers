package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Settings over the grid, as the settings of Scoro UI: the sections on a panel to the left, their frosted groups to the
 * right — rereading the catalog, the folders for videos and for pictures, the app updates, and, after a long press on
 * the heading, the address of the catalog.
 */
final class Settings {
    interface Listener {
        void onFolderChanged();

        void onCatalogUrlChanged();

        void onReloadCatalog();

        void onClose();
    }

    /** The folder of one type: the path, "default", "save", and whether Scoro UI sees it and the app writes there. */
    private final class FolderBox {
        final Catalog.Type type;
        final EditText field;
        final TextView seen;
        final TextView access;
        final TextView note;

        FolderBox(LinearLayout into, Catalog.Type type) {
            this.type = type;
            field = field(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            field.setOnEditorActionListener((v, action, event) -> {
                save();
                return true;
            });
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(field, new LinearLayout.LayoutParams(0, Ui.dp(c, Ui.HEIGHT), 1f));
            TextView byDefault = Ui.button(c, "По умолчанию", Ui.Kind.GLASS);
            byDefault.setOnClickListener(v -> {
                field.setText(Prefs.defaultFolder(type));
                save();
            });
            row.addView(byDefault, beside(ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView saveButton = Ui.button(c, "Сохранить", Ui.Kind.PRIMARY);
            saveButton.setOnClickListener(v -> save());
            row.addView(saveButton, beside(ViewGroup.LayoutParams.WRAP_CONTENT));
            into.addView(row, gap(12));
            LinearLayout pills = new LinearLayout(c);
            pills.setOrientation(LinearLayout.HORIZONTAL);
            seen = Ui.pill(c);
            pills.addView(seen);
            access = Ui.pill(c);
            LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            al.leftMargin = Ui.dp(c, 8);
            pills.addView(access, al);
            into.addView(pills, gap(12));
            note = Ui.text(c, "", 14, Ui.colors.dim);
            into.addView(note, gap(8));
        }

        void show() {
            field.setText(Prefs.folder(c, type));
            check();
        }

        private String what() {
            return type == Catalog.Type.VIDEO ? "ролики" : "картинки";
        }

        void save() {
            String path = field.getText().toString().trim();
            while (path.length() > 1 && path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
            if (!path.startsWith("/") || path.contains("\n") || path.contains("/../") || path.endsWith("/..")) {
                note.setTextColor(Ui.colors.warn);
                note.setText("Нужен полный путь, например " + Prefs.defaultFolder(type));
                note.setVisibility(View.VISIBLE);
                return;
            }
            hideKeyboard();
            field.setText(path);
            if (!path.equals(Prefs.folder(c, type))) {
                Prefs.setFolder(c, type, path);
                listener.onFolderChanged();
            }
            check();
        }

        /** Says whether Scoro UI lists the folder and whether the app writes into it itself or through root. */
        void check() {
            String path = Prefs.folder(c, type);
            seen.setVisibility(View.GONE);
            access.setVisibility(View.GONE);
            note.setTextColor(Ui.colors.dim);
            note.setText("Проверяем папку…");
            note.setVisibility(View.VISIBLE);
            CHECK.execute(() -> {
                boolean direct = new Folder(path).writable();
                boolean listed = Scoro.lists(path, type);
                main.post(() -> {
                    if (!path.equals(Prefs.folder(c, type))) {
                        return;
                    }
                    if (listed) {
                        Ui.setPill(c, seen, "Scoro UI видит эту папку", Ui.colors.accent, R.drawable.ic_scoro);
                    } else {
                        Ui.setPill(c, seen, "Scoro UI эту папку не видит", Ui.colors.warn, 0);
                    }
                    Ui.setPill(c, access, direct ? what() + " пишутся напрямую" : what() + " пишутся через root (su)",
                            direct ? Ui.colors.good : Ui.colors.warn, direct ? R.drawable.ic_check : 0);
                    seen.setVisibility(View.VISIBLE);
                    access.setVisibility(View.VISIBLE);
                    note.setTextColor(Ui.colors.dim);
                    note.setText("Scoro UI берёт " + what() + " из "
                            + (type == Catalog.Type.VIDEO ? Scoro.VIDEO_DIR : Scoro.DIR) + " и её подпапок"
                            + (type == Catalog.Type.VIDEO ? "" : ", кроме video"));
                    note.setVisibility(listed ? View.GONE : View.VISIBLE);
                });
            });
        }
    }

    private static final ExecutorService CHECK = Executors.newSingleThreadExecutor();

    private final Context c;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    final FrameLayout root;
    private final ScrollView scroll;
    private final LinearLayout pane;
    /** The sections in the left panel and their groups in the right one, in the same order. */
    private final List<TextView> navItems = new ArrayList<>();
    private final List<View> groups = new ArrayList<>();
    private final TextView catalogText;
    private final TextView reload;
    private final FolderBox videos;
    private final FolderBox images;
    private final TextView updateText;
    private final TextView installButton;
    private final LinearLayout urlBox;
    private final EditText url;
    private final TextView urlNote;

    Settings(Context c, Listener listener) {
        this.c = c;
        this.listener = listener;
        root = new FrameLayout(c);
        root.setClickable(true);
        root.setVisibility(View.GONE);

        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        int gap = Ui.dp(c, 16);
        row.setPadding(gap, gap, gap, gap);
        root.addView(row, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout nav = new LinearLayout(c);
        nav.setOrientation(LinearLayout.VERTICAL);
        nav.setBackground(Ui.panel(c));
        int pad = Ui.dp(c, 14);
        nav.setPadding(pad, pad, pad, pad);
        row.addView(nav, new LinearLayout.LayoutParams(Ui.dp(c, 330), ViewGroup.LayoutParams.MATCH_PARENT));
        TextView heading = Ui.heading(c, "Настройки");
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setCompoundDrawablesWithIntrinsicBounds(Ui.icon(c, R.drawable.ic_back, Ui.colors.text), null, null,
                null);
        heading.setCompoundDrawablePadding(Ui.dp(c, 10));
        heading.setPadding(Ui.dp(c, 6), 0, Ui.dp(c, 6), 0);
        heading.setBackground(Ui.pressable(Ui.round(c, Color.TRANSPARENT, Ui.CONTROL),
                Ui.round(c, Ui.colors.placeholder, Ui.CONTROL)));
        heading.setContentDescription("Закрыть настройки");
        heading.setOnClickListener(v -> listener.onClose());
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(c, Ui.HEIGHT));
        hl.bottomMargin = Ui.dp(c, 8);
        nav.addView(heading, hl);

        scroll = new ScrollView(c);
        scroll.setVerticalScrollBarEnabled(false);
        pane = new LinearLayout(c);
        pane.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(pane);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        sl.leftMargin = gap;
        row.addView(scroll, sl);
        scroll.setOnScrollChangeListener((v, x, y, oldX, oldY) -> markSection());

        LinearLayout catalogGroup = group("Каталог", nav);
        catalogText = Ui.text(c, "", 16, Ui.colors.dim);
        catalogGroup.addView(catalogText, gap(4));
        reload = Ui.button(c, "Обновить каталог", Ui.Kind.GLASS);
        reload.setOnClickListener(v -> listener.onReloadCatalog());
        catalogGroup.addView(reload, gapWrap(14));
        urlBox = new LinearLayout(c);
        urlBox.setOrientation(LinearLayout.VERTICAL);
        urlBox.setVisibility(View.GONE);
        urlBox.addView(Ui.medium(c, "Адрес каталога", 16, Ui.colors.text), gap(20));
        url = field(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setOnEditorActionListener((v, action, event) -> {
            saveUrl();
            return true;
        });
        LinearLayout urlRow = new LinearLayout(c);
        urlRow.setOrientation(LinearLayout.HORIZONTAL);
        urlRow.addView(url, new LinearLayout.LayoutParams(0, Ui.dp(c, Ui.HEIGHT), 1f));
        TextView urlDefault = Ui.button(c, "По умолчанию", Ui.Kind.GLASS);
        urlDefault.setOnClickListener(v -> {
            url.setText(Prefs.DEFAULT_CATALOG);
            saveUrl();
        });
        urlRow.addView(urlDefault, beside(ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView urlSave = Ui.button(c, "Сохранить", Ui.Kind.PRIMARY);
        urlSave.setOnClickListener(v -> saveUrl());
        urlRow.addView(urlSave, beside(ViewGroup.LayoutParams.WRAP_CONTENT));
        urlBox.addView(urlRow, gap(10));
        urlNote = Ui.text(c, "Пути файлов, постеров, app/latest.json и api/ считаются от этого адреса.", 14,
                Ui.colors.dim);
        urlBox.addView(urlNote, gap(8));
        catalogGroup.addView(urlBox);

        LinearLayout folders = group("Папки", nav);
        folders.addView(Ui.medium(c, "Папка для роликов", 16, Ui.colors.text), gap(4));
        videos = new FolderBox(folders, Catalog.Type.VIDEO);
        folders.addView(Ui.medium(c, "Папка для картинок", 16, Ui.colors.text), gap(22));
        images = new FolderBox(folders, Catalog.Type.IMAGE);

        LinearLayout updates = group("Обновление приложения", nav);
        updateText = Ui.text(c, "", 16, Ui.colors.dim);
        updateText.setLineSpacing(0, 1.2f);
        updates.addView(updateText, gap(4));
        LinearLayout buttons = new LinearLayout(c);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        TextView check = Ui.button(c, "Проверить", Ui.Kind.GLASS);
        check.setOnClickListener(v -> Updater.runAsync(c, Updater.Mode.CHECK));
        buttons.addView(check, new LinearLayout.LayoutParams(Ui.dp(c, 220), Ui.dp(c, Ui.HEIGHT)));
        installButton = Ui.button(c, "Установить", Ui.Kind.PRIMARY);
        installButton.setOnClickListener(v -> Updater.runAsync(c, Updater.Mode.INSTALL));
        LinearLayout.LayoutParams il = new LinearLayout.LayoutParams(Ui.dp(c, 220), Ui.dp(c, Ui.HEIGHT));
        il.leftMargin = Ui.dp(c, 12);
        buttons.addView(installButton, il);
        updates.addView(buttons, gap(14));

        heading.setOnLongClickListener(v -> {
            urlBox.setVisibility(urlBox.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            return true;
        });
        markSection();
    }

    /** A frosted group of the right panel, and its section in the left one: a tap scrolls to the group. */
    private LinearLayout group(String title, LinearLayout nav) {
        LinearLayout g = new LinearLayout(c);
        g.setOrientation(LinearLayout.VERTICAL);
        g.setBackground(Ui.panel(c));
        g.setPadding(Ui.dp(c, 20), Ui.dp(c, 18), Ui.dp(c, 20), Ui.dp(c, 20));
        g.addView(Ui.medium(c, title, 18, Ui.colors.text));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Ui.dp(c, 14);
        pane.addView(g, lp);
        groups.add(g);

        TextView item = Ui.text(c, title, 16, Ui.colors.dim);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setPadding(Ui.dp(c, 16), 0, Ui.dp(c, 16), 0);
        item.setOnClickListener(v -> scroll.smoothScrollTo(0, g.getTop()));
        LinearLayout.LayoutParams il = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(c, Ui.HEIGHT));
        il.bottomMargin = Ui.dp(c, 6);
        nav.addView(item, il);
        navItems.add(item);
        return g;
    }

    /** Lights the section of the group at the top of the right panel; the last one when scrolled to the end. */
    private void markSection() {
        int y = scroll.getScrollY();
        boolean laid = pane.getHeight() > 0;
        boolean end = laid && y + scroll.getHeight() >= pane.getHeight() - 1;
        int on = 0;
        for (int i = 1; laid && i < groups.size(); i++) {
            if (groups.get(i).getTop() <= y + Ui.dp(c, 24)) {
                on = i;
            }
        }
        if (end && y > 0) {
            on = groups.size() - 1;
        }
        for (int i = 0; i < navItems.size(); i++) {
            TextView t = navItems.get(i);
            boolean lit = i == on;
            t.setTextColor(lit ? Ui.colors.text : Ui.colors.dim);
            Ui.setMedium(t, lit);
            t.setBackground(lit ? Ui.round(c, Ui.alpha(Ui.colors.accent, 0.22f), Ui.CONTROL)
                    : Ui.pressable(Ui.round(c, Color.TRANSPARENT, Ui.CONTROL),
                            Ui.round(c, Ui.colors.placeholder, Ui.CONTROL)));
        }
    }

    private EditText field(int type) {
        EditText e = new EditText(c);
        e.setSingleLine(true);
        e.setInputType(type);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        Ui.field(c, e);
        return e;
    }

    private LinearLayout.LayoutParams gap(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(c, topDp);
        return lp;
    }

    private LinearLayout.LayoutParams gapWrap(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                Ui.dp(c, Ui.HEIGHT));
        lp.topMargin = Ui.dp(c, topDp);
        return lp;
    }

    private LinearLayout.LayoutParams beside(int width) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(width, Ui.dp(c, Ui.HEIGHT));
        lp.leftMargin = Ui.dp(c, 12);
        return lp;
    }

    boolean shown() {
        return root.getVisibility() == View.VISIBLE;
    }

    void show() {
        scroll.scrollTo(0, 0);
        videos.show();
        images.show();
        url.setText(Prefs.catalogUrl(c));
        urlBox.setVisibility(Prefs.catalogUrl(c).equals(Prefs.DEFAULT_CATALOG) ? View.GONE : View.VISIBLE);
        root.setVisibility(View.VISIBLE);
        refreshUpdates();
        markSection();
    }

    /** What the screen has: {@code catalog} (null: none), whether it is being reread, the banner text. */
    void setCatalog(Catalog catalog, boolean loading, String problem) {
        StringBuilder s = new StringBuilder();
        if (loading) {
            s.append("Перечитываем каталог…");
        } else if (catalog == null) {
            s.append(problem.isEmpty() ? "Каталог не загружен" : problem);
        } else {
            int videoCount = catalog.filter(Catalog.Type.VIDEO, Collections.<String>emptySet(), null).size();
            s.append("В каталоге: живых обоев — ").append(videoCount).append(", картинок — ")
                    .append(catalog.items.size() - videoCount);
            if (!catalog.updated.isEmpty()) {
                s.append(". Обновлён ").append(Api.when(catalog.updated, TimeZone.getDefault()));
            }
            if (!problem.isEmpty()) {
                s.append("\n").append(problem);
            }
        }
        catalogText.setText(s);
        catalogText.setTextColor(!loading && !problem.isEmpty() ? Ui.colors.warn : Ui.colors.dim);
        Ui.setUsable(c, reload, !loading, Ui.Kind.GLASS);
    }

    void hide() {
        hideKeyboard();
        root.setVisibility(View.GONE);
    }

    private void hideKeyboard() {
        InputMethodManager im = (InputMethodManager) c.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (im != null) {
            im.hideSoftInputFromWindow(root.getWindowToken(), 0);
        }
    }

    private void saveUrl() {
        String u = url.getText().toString().trim();
        if (!Urls.isHttp(u)) {
            urlNote.setTextColor(Ui.colors.warn);
            urlNote.setText("Нужен адрес http(s)://…/catalog.json");
            return;
        }
        hideKeyboard();
        urlNote.setTextColor(Ui.colors.dim);
        urlNote.setText("Сохранено. Пути файлов, постеров, app/latest.json и api/ считаются от этого адреса.");
        if (!u.equals(Prefs.catalogUrl(c))) {
            Prefs.setCatalogUrl(c, u);
            Prefs.setUpdateAvailable(c, "");
            Prefs.setUpdateChecked(c, 0);
            listener.onCatalogUrlChanged();
        }
    }

    void refreshUpdates() {
        Updater.Phase phase = Updater.phase();
        UpdateManifest available = Updater.available(c);
        StringBuilder s = new StringBuilder("Версия приложения ").append(Updater.installedName(c)).append(". ");
        if (phase == Updater.Phase.CHECKING) {
            s.append("Проверяем…");
        } else if (phase == Updater.Phase.DOWNLOADING) {
            s.append("Скачиваем обновление…");
        } else if (phase == Updater.Phase.INSTALLING) {
            s.append("Устанавливаем…");
        } else if (available != null) {
            s.append("Доступна версия ").append(available.versionName).append(" (")
                    .append(Ui.size(available.size)).append(")");
            if (!Updater.stuck(c, available)) {
                s.append(": встанет сама, когда вы выйдете из приложения");
            }
            if (!available.notes.isEmpty()) {
                s.append("\nЧто нового:\n").append(available.notes);
            }
        } else if (Prefs.updateChecked(c) > 0) {
            s.append("Это последняя версия, проверено ").append(new SimpleDateFormat("d MMMM HH:mm",
                    new Locale("ru")).format(new Date(Prefs.updateChecked(c))));
        } else {
            s.append("Обновления ещё не проверялись");
        }
        String err = Prefs.updateError(c);
        if (phase == Updater.Phase.IDLE && !err.isEmpty()) {
            s.append("\n").append(err);
        }
        updateText.setText(s);
        updateText.setTextColor(phase == Updater.Phase.IDLE && !err.isEmpty() ? Ui.colors.warn : Ui.colors.dim);
        Ui.setUsable(c, installButton, available != null && phase == Updater.Phase.IDLE, Ui.Kind.PRIMARY);
    }
}
