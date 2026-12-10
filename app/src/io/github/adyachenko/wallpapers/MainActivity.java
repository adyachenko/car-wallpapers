package io.github.adyachenko.wallpapers;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One screen for the head unit (window 1760x670) in the look of Scoro UI: frosted panels over its blurred background.
 * The left panel, the whole height: the heading "Теги" with, while tags are chosen, their number and "reset the tags",
 * and under it the tag chips by group (several chosen: wallpapers with all of them). The toolbar over the grid:
 * "only downloaded" (a toggle that stays lit) and the switch of the type (all, live, pictures) on the left; the order
 * of the grid, "update the catalog", the QR of the catalog site, "upload" and "settings" on the right. Sizes are
 * pixels of the 1920x720 screen ({@link Ui#designDensity}). The posters take the rest, with the banner over them when there is something to
 * say. A tap on a poster opens its {@link Card}; {@link Settings}, {@link UploadScreen} and {@link SiteQr} lie over
 * the grid too. The catalog is read anew, quietly, every time the screen comes to the front; a newer version of the
 * app is made ready then and installs when the screen is left ({@link Updater}). The
 * screen is made anew when Scoro UI turns day or night.
 */
public final class MainActivity extends Activity implements Settings.Listener {
    private static final String TAB_ALL = "\u0000all";
    private static final String TAB_LOCAL = "\u0000local";
    private static final int COLUMNS = 3;
    /** Opening the screen checks for updates when the last answer is older than this. */
    private static final long RECHECK_MS = 3600_000L;
    private static final int PERMISSIONS = 1;
    private static final int GAP = 16;
    private static final int CHIP = 44;
    private static final String STATE_TAB = "tab";
    private static final String STATE_KIND = "kind";
    private static final String STATE_TAGS = "tags";
    private static final String STATE_CARD = "card";
    private static final String STATE_SETTINGS = "settings";

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    /** The background changed in Scoro UI, its own settings included. */
    private final ContentObserver wallpaperObserver = new ContentObserver(main) {
        @Override
        public void onChange(boolean self) {
            Downloads.refreshWallpaper(MainActivity.this);
            backdrop.update();
        }
    };
    /** Day or night may have changed: the car's light, the settings of Scoro UI. */
    private final ContentObserver themeObserver = new ContentObserver(main) {
        @Override
        public void onChange(boolean self) {
            followTheme();
        }
    };
    private final BroadcastReceiver themeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            followTheme();
        }
    };

    private Catalog catalog;
    private String problem = "";
    private boolean loading;
    /** The catalog is being read on opening the screen: no "updating" in the banner, the grid changes when it comes. */
    private boolean quiet;
    private String tab = TAB_ALL;
    /** Null: videos and pictures. */
    private Catalog.Type kind;
    private Catalog.Sort sort;
    private final Set<String> selected = new LinkedHashSet<>();
    private List<Catalog.Item> shown = Collections.emptyList();
    /** The card open before the screen was made anew: opened again once the catalog is there. */
    private String reopenCard;
    /** The screen is being made anew: the signals of day and night come in bunches. */
    private boolean remaking;

    private Backdrop backdrop;
    private ImageView localButton;
    private LinearLayout kinds;
    private LinearLayout banner;
    private TextView bannerText;
    private TextView bannerGo;
    private LinearLayout tagColumn;
    private TextView reset;
    private TextView sortButton;
    private GridView grid;
    private TextView empty;
    private final PosterAdapter adapter = new PosterAdapter();
    private Card card;
    private Settings settings;
    private UploadScreen upload;
    private SiteQr siteQr;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base.createConfigurationContext(Ui.designDensity(base)));
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Ui.setDark(Scoro.dark(this));
        Ui.loadFonts(this);
        sort = Prefs.sort(this);
        backdrop = new Backdrop(this);
        getWindow().setBackgroundDrawable(backdrop.drawable());
        FrameLayout root = new FrameLayout(this);
        backdrop.attach(root);

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        body.setPadding(dp(GAP), dp(GAP), dp(GAP), dp(GAP));
        root.addView(body, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setBackground(Ui.panel(this));
        side.setPadding(dp(14), 0, dp(14), dp(14));
        body.addView(side, new LinearLayout.LayoutParams(dp(330), ViewGroup.LayoutParams.MATCH_PARENT));
        // The heading row is as high as the toolbar and level with it.
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = Ui.heading(this, "Теги");
        heading.setPadding(dp(2), 0, 0, 0);
        top.addView(heading, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        reset = Ui.chip(this, "", 16, CHIP);
        Ui.setChip(this, reset, true, true, CHIP);
        reset.setPadding(dp(16), 0, dp(10), 0);
        reset.setCompoundDrawablesWithIntrinsicBounds(null, null, Ui.icon(this, R.drawable.ic_close, Ui.colors.text),
                null);
        reset.setCompoundDrawablePadding(dp(6));
        reset.setVisibility(View.GONE);
        reset.setOnClickListener(v -> {
            selected.clear();
            render();
        });
        top.addView(reset, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(CHIP)));
        side.addView(top, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(Ui.HEIGHT)));

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        rl.leftMargin = dp(GAP);
        body.addView(right, rl);
        LinearLayout filters = new LinearLayout(this);
        filters.setOrientation(LinearLayout.HORIZONTAL);
        filters.setGravity(Gravity.CENTER_VERTICAL);
        localButton = Ui.iconButton(this, R.drawable.ic_download, "Только скачанные");
        localButton.setTooltipText("Только скачанные");
        localButton.setOnClickListener(v -> {
            tab = tab.equals(TAB_LOCAL) ? TAB_ALL : TAB_LOCAL;
            grid.setSelection(0);
            render();
        });
        filters.addView(localButton, new LinearLayout.LayoutParams(dp(Ui.HEIGHT), dp(Ui.HEIGHT)));
        kinds = segment();
        LinearLayout.LayoutParams kl = new LinearLayout.LayoutParams(dp(3 * 64), dp(Ui.HEIGHT));
        kl.leftMargin = dp(10);
        filters.addView(kinds, kl);
        filters.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        sortButton = Ui.button(this, "", Ui.Kind.GLASS);
        sortButton.setGravity(Gravity.CENTER);
        sortButton.setCompoundDrawablePadding(dp(10));
        sortButton.setCompoundDrawablesWithIntrinsicBounds(Ui.icon(this, R.drawable.ic_sort, Ui.colors.text), null,
                null, null);
        sortButton.setOnClickListener(v -> {
            sort = sort == Catalog.Sort.POPULAR ? Catalog.Sort.NEW : Catalog.Sort.POPULAR;
            Prefs.setSort(this, sort);
            grid.setSelection(0);
            render();
        });
        filters.addView(sortButton, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(Ui.HEIGHT)));
        filters.addView(refreshButton());
        filters.addView(tool(R.drawable.ic_qr, "Сайт каталога: QR-код для телефона", v -> siteQr.show()));
        filters.addView(tool(R.drawable.ic_upload, "Загрузить свою заставку", v -> openUpload()));
        filters.addView(tool(R.drawable.ic_settings, "Настройки", v -> openSettings()));
        LinearLayout.LayoutParams fl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(Ui.HEIGHT));
        fl.bottomMargin = dp(12);
        right.addView(filters, fl);

        ScrollView tagScroll = new ScrollView(this);
        tagScroll.setVerticalScrollBarEnabled(false);
        tagScroll.setVerticalFadingEdgeEnabled(true);
        tagScroll.setFadingEdgeLength(dp(24));
        tagColumn = new LinearLayout(this);
        tagColumn.setOrientation(LinearLayout.VERTICAL);
        tagColumn.setPadding(0, 0, 0, dp(8));
        tagScroll.addView(tagColumn);
        side.addView(tagScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        banner = new LinearLayout(this);
        banner.setOrientation(LinearLayout.HORIZONTAL);
        banner.setGravity(Gravity.CENTER_VERTICAL);
        banner.setBackground(Ui.outlined(this, Ui.colors.glass, Ui.colors.stroke, Ui.CONTROL));
        banner.setPadding(dp(16), dp(10), dp(16), dp(10));
        banner.setVisibility(View.GONE);
        ImageView dot = new ImageView(this);
        dot.setImageDrawable(Ui.dot(this, Ui.colors.accent));
        banner.addView(dot);
        bannerText = Ui.text(this, "", 15, Ui.colors.text);
        bannerText.setPadding(dp(14), 0, dp(14), 0);
        banner.addView(bannerText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bannerGo = Ui.medium(this, "Открыть настройки", 15, Ui.colors.accent);
        banner.addView(bannerGo);
        banner.setOnClickListener(v -> {
            if (Updater.stuck(this, Updater.available(this)) || problem.contains("обновите")) {
                openSettings();
            }
        });
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.bottomMargin = dp(12);
        right.addView(banner, bl);

        FrameLayout gridBox = new FrameLayout(this);
        grid = new GridView(this);
        grid.setNumColumns(COLUMNS);
        grid.setHorizontalSpacing(dp(14));
        grid.setVerticalSpacing(dp(14));
        grid.setSelector(Ui.color(Color.TRANSPARENT));
        grid.setCacheColorHint(Color.TRANSPARENT);
        grid.setVerticalScrollBarEnabled(false);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((parent, view, position, id) -> openCard(shown.get(position)));
        gridBox.addView(grid);
        empty = Ui.text(this, "", 18, Ui.colors.dim);
        empty.setGravity(Gravity.CENTER);
        gridBox.addView(empty, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        right.addView(gridBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        card = new Card(this, this::closeCard);
        settings = new Settings(this, this);
        upload = new UploadScreen(this, () -> {
            upload.hide();
            followTheme();
        });
        siteQr = new SiteQr(this);
        for (View overlay : new View[] {card.root, settings.root, upload.root, siteQr.root}) {
            backdrop.attach(overlay);
            root.addView(overlay, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
        }

        setContentView(root);
        restore(state);
        render();

        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE}, PERMISSIONS);
        }
        worker.execute(() -> {
            Catalog cached = CatalogStore.cached(this);
            main.post(() -> {
                if (catalog == null && cached != null) {
                    show(cached, "");
                }
            });
        });
    }

    /** Opening the screen, the first time or back from another app: the catalog is read anew, quietly. */
    @Override
    protected void onStart() {
        super.onStart();
        Updater.setForeground(true);
        load(true);
    }

    /**
     * Leaving the screen: a newer version installs now, out of sight; the system ends this process for it. Not while a
     * wallpaper or an upload is on its way: then on the next leave.
     */
    @Override
    protected void onStop() {
        Updater.setForeground(false);
        UpdateManifest up = Updater.available(this);
        if (!isChangingConfigurations() && up != null && !Updater.stuck(this, up) && !Downloads.busy()
                && !upload.sending()) {
            Updater.runAsync(this, Updater.Mode.AUTO);
        }
        super.onStop();
    }

    /** The switches, tags and overlays of the screen before it was made anew for day or night. */
    private void restore(Bundle state) {
        if (state == null) {
            return;
        }
        tab = TAB_LOCAL.equals(state.getString(STATE_TAB)) ? TAB_LOCAL : TAB_ALL;
        String k = state.getString(STATE_KIND, "");
        for (Catalog.Type t : Catalog.Type.values()) {
            if (t.name().equals(k)) {
                kind = t;
            }
        }
        ArrayList<String> tags = state.getStringArrayList(STATE_TAGS);
        if (tags != null) {
            selected.addAll(tags);
        }
        reopenCard = state.getString(STATE_CARD);
        if (state.getBoolean(STATE_SETTINGS)) {
            openSettings();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString(STATE_TAB, tab);
        out.putString(STATE_KIND, kind == null ? "" : kind.name());
        out.putStringArrayList(STATE_TAGS, new ArrayList<>(selected));
        out.putString(STATE_CARD, card.shown() ? card.itemId() : reopenCard);
        out.putBoolean(STATE_SETTINGS, settings.shown());
    }

    @Override
    protected void onResume() {
        super.onResume();
        Downloads.setListener(this::onDownloads);
        Updater.setListener(this::onUpdates);
        observe(Scoro.nameUri(), false, wallpaperObserver);
        observe(Scoro.settingsUri(), true, themeObserver);
        observe(android.provider.Settings.System.getUriFor(Scoro.CAR_DAY_NIGHT), false, themeObserver);
        registerReceiver(themeReceiver, new IntentFilter(Scoro.ACTION_THEME));
        followTheme();
        backdrop.update();
        if (catalog != null) {
            Downloads.refresh(this, catalog);
        }
        card.resume();
        upload.resume();
        onUpdates();
        if (Updater.phase() == Updater.Phase.IDLE
                && System.currentTimeMillis() - Prefs.updateChecked(this) > RECHECK_MS) {
            Updater.runAsync(this, Updater.Mode.PREPARE);
        }
    }

    private void observe(android.net.Uri uri, boolean below, ContentObserver o) {
        try {
            getContentResolver().registerContentObserver(uri, below, o);
        } catch (SecurityException e) {
            // no Scoro UI on this device: Android refuses to observe an authority nobody provides
        }
    }

    @Override
    protected void onPause() {
        Downloads.setListener(null);
        Updater.setListener(null);
        getContentResolver().unregisterContentObserver(wallpaperObserver);
        getContentResolver().unregisterContentObserver(themeObserver);
        unregisterReceiver(themeReceiver);
        card.pause();
        upload.pause();
        super.onPause();
    }

    /** The manifest keeps the screen on a change of the night mode: {@link #followTheme} decides. */
    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        followTheme();
    }

    /**
     * Asks Scoro UI whether it is day or night and makes the screen anew when that changed; not while an upload is
     * open, which would lose the chosen file: closing it asks again.
     */
    private void followTheme() {
        Context app = getApplicationContext();
        worker.execute(() -> {
            boolean night = Scoro.dark(app);
            main.post(() -> {
                if (night != Ui.dark && !upload.shown() && !remaking && !isFinishing()) {
                    remaking = true;
                    recreate();
                }
            });
        });
    }

    /** Deprecated after API 28, which is all the head unit has. */
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (upload.shown()) {
            upload.back();
            followTheme();
        } else if (siteQr.shown()) {
            siteQr.hide();
        } else if (settings.shown()) {
            settings.hide();
        } else if (card.shown()) {
            closeCard();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        if (code == PERMISSIONS && catalog != null) {
            Downloads.refresh(this, catalog);
        }
        backdrop.update();
        upload.permissionsChanged();
        render();
    }

    // ---- catalog ----

    /** {@code quietly}: on opening the screen, without "updating" in the banner. */
    private void load(boolean quietly) {
        if (loading) {
            quiet &= quietly;
            render();
            return;
        }
        loading = true;
        quiet = quietly;
        render();
        worker.execute(() -> {
            CatalogStore.Result r = CatalogStore.load(this);
            main.post(() -> {
                loading = false;
                if (r.catalog != null) {
                    show(r.catalog, r.problem);
                } else {
                    problem = r.problem;
                    render();
                    settings.setCatalog(catalog, false, problem);
                }
            });
        });
    }

    private void show(Catalog c, String why) {
        catalog = c;
        problem = why;
        selected.retainAll(c.tags.keySet());
        Downloads.refresh(this, c);
        buildTags();
        render();
        settings.setCatalog(c, loading, problem);
        if (reopenCard != null) {
            for (Catalog.Item it : c.items) {
                if (it.id.equals(reopenCard)) {
                    openCard(it);
                }
            }
            reopenCard = null;
        }
    }

    // ---- rendering ----

    /** Switches, banner, chips and grid from the current state. */
    private void render() {
        renderTabs();
        renderBanner();
        sortButton.setText(sort == Catalog.Sort.POPULAR ? "Популярные" : "Новые");
        sortButton.setContentDescription("Порядок: " + sortButton.getText());
        if (catalog == null) {
            shown = Collections.emptyList();
            adapter.notifyDataSetChanged();
            reset.setVisibility(View.GONE);
            empty.setText(loading ? "Загружаем каталог…" : "Каталог не загрузился");
            empty.setVisibility(View.VISIBLE);
            return;
        }
        Set<String> only = tab.equals(TAB_LOCAL) ? Downloads.present() : null;
        shown = Catalog.sort(catalog.filter(kind, selected, only), sort);
        adapter.notifyDataSetChanged();
        renderChips(Catalog.tagsOf(shown));
        if (!shown.isEmpty()) {
            empty.setVisibility(View.GONE);
        } else {
            empty.setVisibility(View.VISIBLE);
            if (!selected.isEmpty()) {
                empty.setText("Ничего не нашлось: снимите часть тегов");
            } else if (tab.equals(TAB_LOCAL)) {
                empty.setText(!Downloads.scanned() ? "Смотрим папки…"
                        : kind == Catalog.Type.VIDEO ? "Скачанных живых обоев нет"
                        : kind == Catalog.Type.IMAGE ? "Скачанных картинок нет" : "Скачанных заставок нет");
            } else {
                empty.setText(kind == Catalog.Type.VIDEO ? "Живых обоев в каталоге пока нет"
                        : kind == Catalog.Type.IMAGE ? "Картинок в каталоге пока нет" : "Здесь пока пусто");
            }
        }
    }

    /** "Only downloaded" lit as a chosen tag when on, and the switch of the type. */
    private void renderTabs() {
        boolean on = tab.equals(TAB_LOCAL);
        localButton.setBackground(on ? Ui.chosen(this, Ui.CONTROL) : Ui.glass(this, Ui.CONTROL));
        localButton.setImageDrawable(Ui.icon(this, R.drawable.ic_download, Ui.colors.text));
        int local = catalog == null ? 0 : catalog.filter(kind, Collections.emptySet(), Downloads.present()).size();
        localButton.setContentDescription((on ? "Показаны только скачанные" : "Только скачанные") + ": " + local);
        kinds.removeAllViews();
        addKind(R.drawable.ic_kind_all, "Все заставки", null);
        addKind(R.drawable.ic_kind_video, "Живые обои", Catalog.Type.VIDEO);
        addKind(R.drawable.ic_kind_image, "Картинки", Catalog.Type.IMAGE);
    }

    /** A part of the switch of the type: an icon, the chosen one lit as a chosen tag. */
    private void addKind(int drawable, String meaning, Catalog.Type type) {
        boolean on = kind == type;
        ImageView part = new ImageView(this);
        part.setImageDrawable(Ui.icon(this, drawable, on ? Ui.colors.text : Ui.colors.dim));
        part.setScaleType(ImageView.ScaleType.CENTER);
        part.setContentDescription(meaning);
        part.setTooltipText(meaning);
        part.setSelected(on);
        part.setBackground(on ? Ui.chosen(this, Ui.CONTROL) : Ui.pressable(Ui.round(this, Color.TRANSPARENT, Ui.CONTROL),
                Ui.round(this, Ui.colors.glassPressed, Ui.CONTROL)));
        part.setOnClickListener(v -> {
            kind = type;
            grid.setSelection(0);
            render();
        });
        kinds.addView(part, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
    }

    /**
     * The track of the switch: frosted as the buttons around it, so that the chosen part stands out. No inner gap: the
     * chosen part is as high as the buttons beside it.
     */
    private LinearLayout segment() {
        LinearLayout s = new LinearLayout(this);
        s.setOrientation(LinearLayout.HORIZONTAL);
        s.setBackground(Ui.outlined(this, Ui.colors.glass, Ui.colors.stroke, Ui.CONTROL));
        return s;
    }

    private ImageView tool(int drawable, String meaning, View.OnClickListener click) {
        ImageView b = Ui.iconButton(this, drawable, meaning);
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(Ui.HEIGHT), dp(Ui.HEIGHT));
        lp.leftMargin = dp(10);
        b.setLayoutParams(lp);
        return b;
    }

    /**
     * "Update the catalog": reads it with the banner. The arrow turns once on a tap, the frosted square stays: on a fast
     * network the catalog comes before the banner could be seen.
     */
    private View refreshButton() {
        ImageView arrow = new ImageView(this);
        arrow.setImageDrawable(Ui.icon(this, R.drawable.ic_refresh, Ui.colors.text));
        arrow.setScaleType(ImageView.ScaleType.CENTER);
        FrameLayout b = new FrameLayout(this);
        b.setBackground(Ui.glass(this, Ui.CONTROL));
        b.setContentDescription("Обновить каталог");
        b.setTooltipText("Обновить каталог");
        b.addView(arrow, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        b.setOnClickListener(v -> {
            arrow.animate().cancel();
            arrow.setRotation(0);
            arrow.animate().rotation(360).setDuration(600).start();
            load(false);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(Ui.HEIGHT), dp(Ui.HEIGHT));
        lp.leftMargin = dp(10);
        b.setLayoutParams(lp);
        return b;
    }

    private void renderBanner() {
        List<String> lines = new ArrayList<>();
        if (loading && !quiet && catalog != null) {
            lines.add("Обновляем каталог…");
        } else if (!problem.isEmpty()) {
            lines.add(problem);
        }
        for (Map.Entry<String, String> e : Downloads.folderErrors().entrySet()) {
            lines.add("Папка " + e.getKey() + ": " + e.getValue());
        }
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            lines.add("Нет разрешения на память: скачивание в общую папку пойдёт через root");
        }
        UpdateManifest up = Updater.available(this);
        boolean stuck = Updater.stuck(this, up);
        if (stuck) {
            lines.add("Новая версия приложения " + up.versionName + " не встала сама");
        }
        bannerText.setText(TextUtils.join("\n", lines));
        bannerGo.setVisibility(stuck || problem.contains("обновите") ? View.VISIBLE : View.GONE);
        banner.setVisibility(lines.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** One chip per tag of the catalog, by group; the state of the chips is set by {@link #renderChips}. */
    private void buildTags() {
        tagColumn.removeAllViews();
        for (Catalog.TagGroup g : catalog.groups) {
            TextView title = Ui.label(this, g.title);
            title.setPadding(dp(2), dp(14), 0, dp(8));
            tagColumn.addView(title);
            FlowLayout flow = new FlowLayout(this, dp(8));
            for (Catalog.Tag tag : g.tags) {
                TextView chip = Ui.chip(this, tag.title, 16, CHIP);
                chip.setTag(tag.id);
                chip.setOnClickListener(v -> {
                    if (!selected.remove(tag.id)) {
                        selected.add(tag.id);
                    }
                    grid.setSelection(0);
                    render();
                });
                flow.addView(chip);
            }
            tagColumn.addView(flow);
        }
    }

    /** Chosen chips in the accent; a chip that would empty the grid dimmed and inert. */
    private void renderChips(Set<String> reachable) {
        reset.setVisibility(selected.isEmpty() ? View.GONE : View.VISIBLE);
        reset.setText(String.valueOf(selected.size()));
        reset.setContentDescription("Сбросить теги: выбрано " + selected.size());
        for (int i = 0; i < tagColumn.getChildCount(); i++) {
            View v = tagColumn.getChildAt(i);
            if (!(v instanceof FlowLayout)) {
                continue;
            }
            FlowLayout flow = (FlowLayout) v;
            for (int j = 0; j < flow.getChildCount(); j++) {
                TextView chip = (TextView) flow.getChildAt(j);
                String id = (String) chip.getTag();
                boolean on = selected.contains(id);
                Ui.setChip(this, chip, on, on || reachable.contains(id), CHIP);
            }
        }
    }

    // ---- downloads and updates ----

    private void onDownloads() {
        if (tab.equals(TAB_LOCAL)) {
            render();
        } else {
            renderTabs();
            renderBanner();
            adapter.notifyDataSetChanged();
        }
        card.refresh();
    }

    private void onUpdates() {
        renderBanner();
        if (settings.shown()) {
            settings.refreshUpdates();
        }
    }

    // ---- overlays ----

    private void openCard(Catalog.Item item) {
        card.show(catalog, item);
    }

    private void closeCard() {
        card.hide();
    }

    private void openSettings() {
        settings.show();
        settings.setCatalog(catalog, loading, problem);
    }

    private void openUpload() {
        upload.show(catalog);
    }

    @Override
    public void onReloadCatalog() {
        load(false);
        settings.setCatalog(catalog, loading, problem);
    }

    @Override
    public void onFolderChanged() {
        if (catalog != null) {
            Downloads.refresh(this, catalog);
        }
    }

    @Override
    public void onCatalogUrlChanged() {
        load(false);
        Updater.runAsync(this, Updater.Mode.CHECK);
    }

    @Override
    public void onClose() {
        settings.hide();
    }

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    // ---- grid ----

    private final class PosterAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return shown.size();
        }

        @Override
        public Object getItem(int position) {
            return shown.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convert, ViewGroup parent) {
            Cell cell = convert == null ? new Cell() : (Cell) convert.getTag();
            cell.bind(shown.get(position));
            return cell.root;
        }
    }

    /**
     * A frosted tile: the poster with its title and the count of downloads; a play mark on live wallpapers, "Фон" on
     * the background of Scoro UI, a mark for downloaded ones and the progress of a download.
     */
    private final class Cell {
        final LinearLayout root = new LinearLayout(MainActivity.this);
        final ImageView image = new ImageView(MainActivity.this);
        final ImageView play = new ImageView(MainActivity.this);
        final TextView badge = Ui.medium(MainActivity.this, "", 14, Color.WHITE);
        final ProgressBar bar = Ui.bar(MainActivity.this);
        final TextView title = Ui.text(MainActivity.this, "", 16, Ui.colors.text);
        final TextView count = Ui.medium(MainActivity.this, "", 14, Ui.colors.dim);

        Cell() {
            root.setOrientation(LinearLayout.VERTICAL);
            root.setTag(this);
            root.setBackground(Ui.glass(MainActivity.this, 22));
            root.setPadding(dp(8), dp(8), dp(8), dp(6));
            AspectFrame frame = new AspectFrame(MainActivity.this);
            frame.setBackground(Ui.round(MainActivity.this, Ui.colors.placeholder, Ui.POSTER));
            frame.setClipToOutline(true);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            frame.addView(image, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            badge.setGravity(Gravity.CENTER);
            FrameLayout.LayoutParams bl = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
            bl.topMargin = dp(10);
            bl.rightMargin = dp(10);
            frame.addView(badge, bl);
            play.setImageResource(R.drawable.ic_play);
            play.setContentDescription("Живые обои");
            FrameLayout.LayoutParams ml = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.START);
            ml.leftMargin = dp(10);
            ml.bottomMargin = dp(10);
            frame.addView(play, ml);
            bar.setProgressBackgroundTintList(ColorStateList.valueOf(0x40FFFFFF));
            frame.addView(bar, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6),
                    Gravity.BOTTOM));
            root.addView(frame, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout under = new LinearLayout(MainActivity.this);
            under.setOrientation(LinearLayout.HORIZONTAL);
            under.setGravity(Gravity.CENTER_VERTICAL);
            under.setPadding(dp(6), dp(8), dp(6), 0);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            under.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            count.setSingleLine(true);
            count.setPadding(dp(10), 0, 0, 0);
            under.addView(count);
            root.addView(under);
        }

        void bind(Catalog.Item item) {
            title.setText(item.title);
            play.setVisibility(item.type == Catalog.Type.VIDEO ? View.VISIBLE : View.GONE);
            // No count until somebody downloads it: "↓ 0" on every new wallpaper says nothing.
            count.setText(item.downloads > 0 ? "↓ " + item.downloads : "");
            count.setContentDescription(item.downloads > 0 ? "Скачиваний: " + item.downloads : null);
            count.setVisibility(item.downloads > 0 ? View.VISIBLE : View.GONE);
            Posters.show(MainActivity.this, image, item, 480);
            Downloads.Progress p = Downloads.progress(item.id);
            Local.State s = Downloads.state(item.id);
            bar.setVisibility(p != null ? View.VISIBLE : View.GONE);
            if (p != null) {
                bar.setIndeterminate(p.queued());
                bar.setProgress(p.percent());
                badge(p.queued() ? "В очереди" : p.percent() + "%", Ui.ON_PICTURE_STRONG);
            } else if (Downloads.isWallpaper(MainActivity.this, item)) {
                badge("Фон", Ui.colors.accent);
                badge.setContentDescription("Стоит фоном");
            } else if (s == Local.State.DOWNLOADED) {
                icon(R.drawable.ic_downloaded, "Скачано");
            } else if (s == Local.State.OUTDATED) {
                icon(R.drawable.ic_outdated, "Новая версия");
            } else {
                badge.setVisibility(View.GONE);
            }
        }

        /** A text pill: "Фон", or the progress of a download. */
        private void badge(String text, int color) {
            badge.setText(text);
            badge.setContentDescription(null);
            badge.setPadding(dp(12), 0, dp(12), 0);
            badge.setMinWidth(0);
            badge.setMinHeight(dp(30));
            badge.setBackground(Ui.round(MainActivity.this, color, 15));
            badge.setVisibility(View.VISIBLE);
        }

        /** A round mark (res/drawable): downloaded, or downloaded but changed on the server. */
        private void icon(int drawable, String meaning) {
            badge.setText("");
            badge.setContentDescription(meaning);
            badge.setPadding(0, 0, 0, 0);
            badge.setMinWidth(dp(30));
            badge.setMinHeight(dp(30));
            badge.setBackground(getDrawable(drawable));
            badge.setVisibility(View.VISIBLE);
        }
    }
}
