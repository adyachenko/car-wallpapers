package io.github.adyachenko.wallpapers;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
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
import java.util.Collections;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Settings over the grid: rereading the catalog, the folders for videos and for pictures, the app updates, and, after
 * a long press on the heading, the address of the catalog.
 */
final class Settings {
    interface Listener {
        void onFolderChanged();

        void onCatalogUrlChanged();

        void onReloadCatalog();

        void onClose();
    }

    /** The folder of one type: the path, "default", "save" and whether the app writes there itself. */
    private final class FolderBox {
        final Catalog.Type type;
        final EditText field;
        final TextView note;

        FolderBox(LinearLayout into, Catalog.Type type, String title) {
            this.type = type;
            into.addView(section(title));
            field = field(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            field.setOnEditorActionListener((v, action, event) -> {
                save();
                return true;
            });
            into.addView(field, fieldLp());
            into.addView(row(Ui.button(c, "По умолчанию", false), v -> {
                field.setText(Prefs.defaultFolder(type));
                save();
            }, Ui.button(c, "Сохранить", true), v -> save()));
            note = Ui.text(c, "", 18, Ui.MUTED);
            note.setPadding(0, Ui.dp(c, 10), 0, 0);
            into.addView(note);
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
                note.setTextColor(Ui.WARN);
                note.setText("Нужен полный путь, например " + Prefs.defaultFolder(type));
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

        /** Says whether the app writes into the folder itself or through root. */
        void check() {
            String path = Prefs.folder(c, type);
            note.setTextColor(Ui.MUTED);
            note.setText("Проверяем папку…");
            CHECK.execute(() -> {
                boolean direct = new Folder(path).writable();
                main.post(() -> {
                    if (!path.equals(Prefs.folder(c, type))) {
                        return;
                    }
                    note.setTextColor(direct ? Ui.GOOD : Ui.WARN);
                    note.setText(direct ? "Папка доступна приложению: " + what() + " пишутся в неё напрямую"
                            : "Приложению папка недоступна: " + what() + " будут копироваться в неё через root (su)");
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
        root.setBackgroundColor(Ui.BG);
        root.setClickable(true);
        root.setVisibility(View.GONE);

        scroll = new ScrollView(c);
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(c, 24);
        col.setPadding(Ui.dp(c, 48), pad, Ui.dp(c, 48), pad);
        scroll.addView(col);
        root.addView(scroll, new FrameLayout.LayoutParams(Ui.dp(c, 1200), ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER_HORIZONTAL));

        LinearLayout top = new LinearLayout(c);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = Ui.heading(c, "Настройки");
        heading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        top.addView(heading, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView close = Ui.button(c, "Закрыть", false);
        close.setOnClickListener(v -> listener.onClose());
        top.addView(close, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(c, 64)));
        col.addView(top);

        col.addView(section("Каталог"));
        catalogText = Ui.text(c, "", 18, Ui.MUTED);
        catalogText.setPadding(0, 0, 0, Ui.dp(c, 12));
        col.addView(catalogText);
        reload = Ui.button(c, "Обновить каталог", false);
        reload.setOnClickListener(v -> listener.onReloadCatalog());
        col.addView(reload, new LinearLayout.LayoutParams(Ui.dp(c, 280), Ui.dp(c, 64)));

        LinearLayout urlSlot = new LinearLayout(c);
        urlSlot.setOrientation(LinearLayout.VERTICAL);
        col.addView(urlSlot);

        videos = new FolderBox(col, Catalog.Type.VIDEO, "Папка для роликов");
        images = new FolderBox(col, Catalog.Type.IMAGE, "Папка для картинок");

        col.addView(section("Обновление приложения"));
        updateText = Ui.text(c, "", 18, Ui.MUTED);
        updateText.setPadding(0, 0, 0, Ui.dp(c, 12));
        col.addView(updateText);
        TextView check = Ui.button(c, "Проверить", false);
        installButton = Ui.button(c, "Установить", true);
        col.addView(row(check, v -> Updater.runAsync(c, Updater.Mode.CHECK),
                installButton, v -> Updater.runAsync(c, Updater.Mode.INSTALL)));

        urlBox = new LinearLayout(c);
        urlBox.setOrientation(LinearLayout.VERTICAL);
        urlBox.setVisibility(View.GONE);
        urlBox.addView(section("Адрес каталога"));
        url = field(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setOnEditorActionListener((v, action, event) -> {
            saveUrl();
            return true;
        });
        urlBox.addView(url, fieldLp());
        urlBox.addView(row(Ui.button(c, "По умолчанию", false), v -> {
            url.setText(Prefs.DEFAULT_CATALOG);
            saveUrl();
        }, Ui.button(c, "Сохранить", true), v -> saveUrl()));
        urlNote = Ui.text(c, "Пути файлов, постеров, app/latest.json и api/ считаются от этого адреса.", 18, Ui.MUTED);
        urlNote.setPadding(0, Ui.dp(c, 10), 0, 0);
        urlBox.addView(urlNote);
        urlSlot.addView(urlBox);
        heading.setOnLongClickListener(v -> {
            urlBox.setVisibility(urlBox.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            return true;
        });
    }

    private TextView section(String s) {
        TextView t = Ui.heading(c, s);
        t.setPadding(0, Ui.dp(c, 28), 0, Ui.dp(c, 12));
        return t;
    }

    private EditText field(int type) {
        EditText e = new EditText(c);
        e.setSingleLine(true);
        e.setInputType(type);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        e.setTextColor(Ui.TEXT);
        e.setBackground(Ui.round(c, Ui.CARD, 10));
        int pad = Ui.dp(c, 16);
        e.setPadding(pad, 0, pad, 0);
        return e;
    }

    private LinearLayout.LayoutParams fieldLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(c, 64));
        lp.bottomMargin = Ui.dp(c, 12);
        return lp;
    }

    private LinearLayout row(TextView a, View.OnClickListener onA, TextView b, View.OnClickListener onB) {
        LinearLayout r = new LinearLayout(c);
        r.setOrientation(LinearLayout.HORIZONTAL);
        a.setOnClickListener(onA);
        b.setOnClickListener(onB);
        LinearLayout.LayoutParams la = new LinearLayout.LayoutParams(Ui.dp(c, 280), Ui.dp(c, 64));
        la.rightMargin = Ui.dp(c, 12);
        r.addView(a, la);
        r.addView(b, new LinearLayout.LayoutParams(Ui.dp(c, 280), Ui.dp(c, 64)));
        return r;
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
        catalogText.setTextColor(!loading && !problem.isEmpty() ? Ui.WARN : Ui.MUTED);
        reload.setEnabled(!loading);
        reload.setAlpha(loading ? 0.4f : 1f);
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
            urlNote.setTextColor(Ui.WARN);
            urlNote.setText("Нужен адрес http(s)://…/catalog.json");
            return;
        }
        hideKeyboard();
        urlNote.setTextColor(Ui.MUTED);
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
        updateText.setTextColor(phase == Updater.Phase.IDLE && !err.isEmpty() ? Ui.WARN : Ui.MUTED);
        boolean can = available != null && phase == Updater.Phase.IDLE;
        installButton.setEnabled(can);
        installButton.setAlpha(can ? 1f : 0.4f);
    }
}
