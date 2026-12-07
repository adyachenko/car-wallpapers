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
 * The left panel holds every control: the switches "Все | Скачанные" and "Все | Живые | Картинки" on top, the tag chips
 * by group under them (several chosen: wallpapers with all of them), "reset the tags", and at the bottom the order of
 * the grid, "upload" and "settings". The posters take the rest, with the banner over them when there is something to
 * say. A tap on a poster opens its {@link Card}; {@link Settings} and {@link UploadScreen} lie over the grid too. The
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
    private LinearLayout segment;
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
        side.setPadding(dp(14), dp(14), dp(14), dp(14));
        body.addView(side, new LinearLayout.LayoutParams(dp(330), ViewGroup.LayoutParams.MATCH_PARENT));
        segment = segment();
        side.addView(segment, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(Ui.HEIGHT)));
        kinds = segment();
        side.addView(kinds, below(ViewGroup.LayoutParams.MATCH_PARENT, dp(Ui.HEIGHT), 12));
        ScrollView tagScroll = new ScrollView(this);
        tagScroll.setVerticalScrollBarEnabled(false);
        tagScroll.setVerticalFadingEdgeEnabled(true);
        tagScroll.setFadingEdgeLength(dp(48));
        tagColumn = new LinearLayout(this);
        tagColumn.setOrientation(LinearLayout.VERTICAL);
        tagColumn.setPadding(0, 0, 0, dp(8));
        tagScroll.addView(tagColumn);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        tl.topMargin = dp(4);
        side.addView(tagScroll, tl);
        reset = Ui.medium(this, "✕  Сбросить теги", 15, Ui.colors.accent);
        reset.setGravity(Gravity.CENTER_VERTICAL);
        reset.setPadding(dp(4), 0, dp(4), 0);
        reset.setVisibility(View.GONE);
        reset.setOnClickListener(v -> {
            selected.clear();
            render();
        });
        side.addView(reset, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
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
        tools.addView(sortButton, new LinearLayout.LayoutParams(0, dp(Ui.HEIGHT), 1f));
        tools.addView(tool(R.drawable.ic_upload, "Загрузить свою заставку", v -> openUpload()));
        tools.addView(tool(R.drawable.ic_settings, "Настройки", v -> openSettings()));
        side.addView(tools, below(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 4));

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        rl.leftMargin = dp(GAP);
        body.addView(right, rl);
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
            if (Updater.available(this) != null || (problem.contains("обновите"))) {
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
        for (View overlay : new View[] {card.root, settings.root, upload.root}) {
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
        load();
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
            Updater.runAsync(this, Updater.Mode.CHECK);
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

    private void load() {
        if (loading) {
            return;
        }
        loading = true;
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

    /** Both switches; their counts follow the switch of the type, not the tags. */
    private void renderTabs() {
        segment.removeAllViews();
        Set<String> none = Collections.emptySet();
        int all = catalog == null ? 0 : catalog.filter(kind, none, null).size();
        int local = catalog == null ? 0 : catalog.filter(kind, none, Downloads.present()).size();
        addPart(segment, catalog != null ? "Все · " + all : "Все", tab.equals(TAB_ALL), v -> {
            tab = TAB_ALL;
            grid.setSelection(0);
            render();
        });
        addPart(segment, local > 0 ? "Скачанные · " + local : "Скачанные", tab.equals(TAB_LOCAL), v -> {
            tab = TAB_LOCAL;
            grid.setSelection(0);
            render();
        });
        kinds.removeAllViews();
        addKind("Все", null);
        addKind("Живые", Catalog.Type.VIDEO);
        addKind("Картинки", Catalog.Type.IMAGE);
    }

    private void addKind(String title, Catalog.Type type) {
        addPart(kinds, title, kind == type, v -> {
            kind = type;
            grid.setSelection(0);
            render();
        });
    }

    /** A track of equal parts, as the switches of Scoro UI: the one on filled. */
    private LinearLayout segment() {
        LinearLayout s = new LinearLayout(this);
        s.setOrientation(LinearLayout.HORIZONTAL);
        s.setPadding(dp(4), dp(4), dp(4), dp(4));
        s.setBackground(Ui.round(this, Ui.colors.placeholder, Ui.CONTROL));
        return s;
    }

    private void addPart(LinearLayout into, String title, boolean on, View.OnClickListener click) {
        TextView t = Ui.medium(this, title, 16, on ? Ui.colors.onFill : Ui.colors.dim);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setBackground(on ? Ui.round(this, Ui.colors.fill, 12)
                : Ui.pressable(Ui.round(this, Color.TRANSPARENT, 12), Ui.round(this, Ui.colors.placeholder, 12)));
        t.setOnClickListener(click);
        into.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
    }

    private ImageView tool(int drawable, String meaning, View.OnClickListener click) {
        ImageView b = Ui.iconButton(this, drawable, meaning);
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(Ui.HEIGHT), dp(Ui.HEIGHT));
        lp.leftMargin = dp(10);
        b.setLayoutParams(lp);
        return b;
    }

    private LinearLayout.LayoutParams below(int width, int height, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(width, height);
        lp.topMargin = dp(topDp);
        return lp;
    }

    private void renderBanner() {
        List<String> lines = new ArrayList<>();
        if (loading && catalog != null) {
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
        if (up != null) {
            lines.add("Вышла новая версия приложения — " + up.versionName);
        }
        bannerText.setText(TextUtils.join("\n", lines));
        bannerGo.setVisibility(up != null || problem.contains("обновите") ? View.VISIBLE : View.GONE);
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
        load();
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
        load();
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
