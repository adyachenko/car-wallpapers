package io.github.adyachenko.wallpapers;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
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
 * One screen for the head unit (window 1760x670). The left column holds every control: the switches
 * "Все | Скачанные" and "Все | Живые | Картинки" on top, the tag chips by group under them (several chosen: wallpapers
 * with all of them), "reset the tags", and at the bottom the order of the grid, "upload" and "settings". The posters
 * take the rest, with the banner over them when there is something to say. A tap on a poster opens its {@link Card};
 * {@link Settings} and {@link UploadScreen} lie over the grid too.
 */
public final class MainActivity extends Activity implements Settings.Listener {
    private static final String TAB_ALL = "\u0000all";
    private static final String TAB_LOCAL = "\u0000local";
    private static final int COLUMNS = 3;
    /** Opening the screen checks for updates when the last answer is older than this. */
    private static final long RECHECK_MS = 3600_000L;
    private static final int PERMISSIONS = 1;
    /** The height of the switches, dp: a finger in a moving car. */
    private static final int SEGMENT = 56;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private Catalog catalog;
    private String problem = "";
    private boolean loading;
    private String tab = TAB_ALL;
    /** Null: videos and pictures. */
    private Catalog.Type kind;
    private Catalog.Sort sort;
    private final Set<String> selected = new LinkedHashSet<>();
    private List<Catalog.Item> shown = Collections.emptyList();

    private LinearLayout segment;
    private LinearLayout kinds;
    private TextView banner;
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
        sort = Prefs.sort(this);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG);

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(body, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setPadding(dp(16), dp(12), dp(8), dp(12));
        body.addView(side, new LinearLayout.LayoutParams(dp(330), ViewGroup.LayoutParams.MATCH_PARENT));
        segment = segment();
        side.addView(segment, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(SEGMENT)));
        kinds = segment();
        LinearLayout.LayoutParams kl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                dp(SEGMENT));
        kl.topMargin = dp(8);
        side.addView(kinds, kl);
        ScrollView tagScroll = new ScrollView(this);
        tagColumn = new LinearLayout(this);
        tagColumn.setOrientation(LinearLayout.VERTICAL);
        tagColumn.setPadding(0, dp(4), 0, dp(8));
        tagScroll.addView(tagColumn);
        side.addView(tagScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        reset = Ui.text(this, "✕  Сбросить теги", 19, Ui.ACCENT);
        reset.setGravity(Gravity.CENTER_VERTICAL);
        reset.setPadding(dp(8), 0, dp(8), 0);
        reset.setBackground(Ui.pressable(this, Color.TRANSPARENT, Ui.CARD_PRESSED, 12));
        reset.setVisibility(View.GONE);
        reset.setOnClickListener(v -> {
            selected.clear();
            render();
        });
        side.addView(reset, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setPadding(0, dp(8), 0, 0);
        sortButton = Ui.text(this, "", 18, Ui.TEXT);
        sortButton.setGravity(Gravity.CENTER_VERTICAL);
        sortButton.setSingleLine(true);
        sortButton.setPadding(dp(14), 0, dp(8), 0);
        sortButton.setCompoundDrawablePadding(dp(6));
        sortButton.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_sort, 0, 0, 0);
        sortButton.setBackground(Ui.pressable(this, Ui.CARD, Ui.CARD_PRESSED, 32));
        sortButton.setOnClickListener(v -> {
            sort = sort == Catalog.Sort.POPULAR ? Catalog.Sort.NEW : Catalog.Sort.POPULAR;
            Prefs.setSort(this, sort);
            grid.setSelection(0);
            render();
        });
        tools.addView(sortButton, new LinearLayout.LayoutParams(0, dp(64), 1f));
        tools.addView(iconButton(R.drawable.ic_upload, "Загрузить свою заставку", v -> openUpload()));
        tools.addView(iconButton(R.drawable.ic_settings, "Настройки", v -> openSettings()));
        side.addView(tools);

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        body.addView(right, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        banner = Ui.text(this, "", 18, Ui.TEXT);
        banner.setBackground(Ui.round(this, Ui.BANNER, 12));
        banner.setPadding(dp(20), dp(10), dp(20), dp(10));
        banner.setVisibility(View.GONE);
        banner.setOnClickListener(v -> {
            if (Updater.available(this) != null || (problem.contains("обновите"))) {
                openSettings();
            }
        });
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.setMargins(dp(8), dp(12), dp(16), 0);
        right.addView(banner, bl);

        FrameLayout gridBox = new FrameLayout(this);
        grid = new GridView(this);
        grid.setNumColumns(COLUMNS);
        grid.setHorizontalSpacing(dp(16));
        grid.setVerticalSpacing(dp(16));
        grid.setPadding(dp(8), dp(12), dp(16), dp(16));
        grid.setClipToPadding(false);
        grid.setSelector(Ui.color(Color.TRANSPARENT));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((parent, view, position, id) -> openCard(shown.get(position)));
        gridBox.addView(grid);
        empty = Ui.text(this, "", 22, Ui.MUTED);
        empty.setGravity(Gravity.CENTER);
        gridBox.addView(empty, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        right.addView(gridBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        card = new Card(this, this::closeCard);
        root.addView(card.root, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        settings = new Settings(this, this);
        root.addView(settings.root, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        upload = new UploadScreen(this, () -> upload.hide());
        root.addView(upload.root, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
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

    @Override
    protected void onResume() {
        super.onResume();
        Downloads.setListener(this::onDownloads);
        Updater.setListener(this::onUpdates);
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

    @Override
    protected void onPause() {
        Downloads.setListener(null);
        Updater.setListener(null);
        card.pause();
        upload.pause();
        super.onPause();
    }

    /** Deprecated after API 28, which is all the head unit has. */
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (upload.shown()) {
            upload.back();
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
        addPart(segment, catalog != null ? "Все · " + all : "Все", tab.equals(TAB_ALL), 19, v -> {
            tab = TAB_ALL;
            grid.setSelection(0);
            render();
        });
        addPart(segment, local > 0 ? "Скачанные · " + local : "Скачанные", tab.equals(TAB_LOCAL), 19, v -> {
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
        addPart(kinds, title, kind == type, 18, v -> {
            kind = type;
            grid.setSelection(0);
            render();
        });
    }

    /** A rounded strip of equal parts, one of them on. */
    private LinearLayout segment() {
        LinearLayout s = new LinearLayout(this);
        s.setOrientation(LinearLayout.HORIZONTAL);
        s.setPadding(dp(4), dp(4), dp(4), dp(4));
        s.setBackground(Ui.round(this, Ui.CARD, SEGMENT / 2f));
        return s;
    }

    private void addPart(LinearLayout into, String title, boolean on, float sp, View.OnClickListener click) {
        TextView t = Ui.text(this, title, sp, on ? Ui.ON_ACCENT : Ui.TEXT);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        float r = (SEGMENT - 8) / 2f;
        t.setBackground(on ? Ui.round(this, Ui.ACCENT, r) : Ui.pressable(this, Color.TRANSPARENT, Ui.CARD_PRESSED, r));
        t.setOnClickListener(click);
        into.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
    }

    /** A round button with an icon from res/drawable. */
    private ImageView iconButton(int drawable, String meaning, View.OnClickListener click) {
        ImageView b = new ImageView(this);
        b.setImageResource(drawable);
        b.setScaleType(ImageView.ScaleType.CENTER);
        b.setContentDescription(meaning);
        b.setBackground(Ui.pressable(this, Ui.CARD, Ui.CARD_PRESSED, 32));
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(58), dp(64));
        lp.leftMargin = dp(8);
        b.setLayoutParams(lp);
        return b;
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
            lines.add("Доступна новая версия приложения " + up.versionName + " — нажмите, чтобы открыть настройки");
        }
        banner.setText(TextUtils.join("\n", lines));
        banner.setVisibility(lines.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** One chip per tag of the catalog, by group; the state of the chips is set by {@link #renderChips}. */
    private void buildTags() {
        tagColumn.removeAllViews();
        for (Catalog.TagGroup g : catalog.groups) {
            TextView title = Ui.text(this, g.title, 18, Ui.MUTED);
            title.setPadding(dp(4), dp(12), 0, dp(8));
            tagColumn.addView(title);
            FlowLayout flow = new FlowLayout(this, dp(8));
            for (Catalog.Tag tag : g.tags) {
                TextView chip = Ui.text(this, tag.title, 19, Ui.TEXT);
                chip.setTag(tag.id);
                chip.setGravity(Gravity.CENTER);
                chip.setMinHeight(dp(52));
                chip.setPadding(dp(18), 0, dp(18), 0);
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

    /** Chosen chips in the accent colour; a chip that would empty the grid dimmed and inert. */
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
                boolean live = on || reachable.contains(id);
                chip.setEnabled(live);
                chip.setTextColor(on ? Ui.ON_ACCENT : live ? Ui.TEXT : Ui.DIM);
                chip.setBackground(on ? Ui.round(this, Ui.ACCENT, 26)
                        : Ui.pressable(this, live ? Ui.CARD : Color.rgb(0x18, 0x1e, 0x28), Ui.CARD_PRESSED, 26));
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
     * A poster with its title and the count of downloads; a play mark on live wallpapers, an icon for downloaded
     * ones and the progress of a download.
     */
    private final class Cell {
        final LinearLayout root = new LinearLayout(MainActivity.this);
        final ImageView image = new ImageView(MainActivity.this);
        final ImageView play = new ImageView(MainActivity.this);
        final TextView badge = Ui.text(MainActivity.this, "", 16, Ui.ON_ACCENT);
        final ProgressBar bar = Ui.bar(MainActivity.this);
        final TextView title = Ui.text(MainActivity.this, "", 20, Ui.TEXT);
        final TextView count = Ui.text(MainActivity.this, "", 18, Ui.MUTED);

        Cell() {
            root.setOrientation(LinearLayout.VERTICAL);
            root.setTag(this);
            root.setBackground(Ui.pressable(MainActivity.this, Ui.CARD, Ui.CARD_PRESSED, 12));
            root.setPadding(0, 0, 0, dp(8));
            AspectFrame frame = new AspectFrame(MainActivity.this);
            frame.setBackground(Ui.round(MainActivity.this, Color.rgb(0x0e, 0x12, 0x18), 12));
            frame.setClipToOutline(true);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            frame.addView(image, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            badge.setTypeface(Typeface.DEFAULT_BOLD);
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
            FrameLayout.LayoutParams pl = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(16),
                    Gravity.BOTTOM);
            frame.addView(bar, pl);
            root.addView(frame, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout under = new LinearLayout(MainActivity.this);
            under.setOrientation(LinearLayout.HORIZONTAL);
            under.setGravity(Gravity.CENTER_VERTICAL);
            under.setPadding(dp(14), dp(8), dp(14), 0);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            under.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            count.setSingleLine(true);
            count.setPadding(dp(12), 0, 0, 0);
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
                badge(p.queued() ? "В очереди" : p.percent() + "%", Ui.ACCENT);
            } else if (s == Local.State.DOWNLOADED) {
                icon(R.drawable.ic_downloaded, "Скачано");
            } else if (s == Local.State.OUTDATED) {
                icon(R.drawable.ic_outdated, "Новая версия");
            } else {
                badge.setVisibility(View.GONE);
            }
        }

        /** A text pill: the progress of a download. */
        private void badge(String text, int color) {
            badge.setText(text);
            badge.setTextSize(16);
            badge.setContentDescription(null);
            badge.setPadding(dp(12), dp(4), dp(12), dp(4));
            badge.setMinWidth(0);
            badge.setMinHeight(0);
            badge.setBackground(Ui.round(MainActivity.this, color, 14));
            badge.setVisibility(View.VISIBLE);
        }

        /** A round icon (res/drawable): downloaded, or downloaded but changed on the server. */
        private void icon(int drawable, String meaning) {
            badge.setText("");
            badge.setContentDescription(meaning);
            badge.setPadding(0, 0, 0, 0);
            badge.setMinWidth(dp(40));
            badge.setMinHeight(dp(40));
            badge.setBackground(getDrawable(drawable));
            badge.setVisibility(View.VISIBLE);
        }
    }
}
