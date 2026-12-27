package com.davz1337.logitfiles;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.ServiceConnection;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.ThumbnailUtils;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.Menu;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.function.IntConsumer;

import rikka.shizuku.Shizuku;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Explorador de archivos oscuro y ligero, distribución clásica de explorador:
 * pestañas, menús desplegables, FAB y visor ZIP sin extraer.
 * El trabajo pesado (ZIP) lo hace el núcleo Rust; el listado y el filtro
 * van en segundo plano y la lista recicla vistas sin asignaciones pesadas.
 */
public class MainActivity extends Activity {
    private static final int BG = Color.parseColor("#101216");
    private static final int SURFACE = Color.parseColor("#171A21");
    private static final int CARD = Color.parseColor("#1B1E26");
    private static final int DIVIDER = Color.parseColor("#20242F");
    private static final int TEXT = Color.parseColor("#F2F4F8");
    private static final int MUTED = Color.parseColor("#9AA3B2");
    private static final int ACCENT = Color.parseColor("#0F766E");
    private static final int ACCENT_TEXT = Color.parseColor("#2DD4BF");
    private static final int SELECTED_BG = Color.parseColor("#14332F");
    private static final int DANGER = Color.parseColor("#F87171");

    private static final int SORT_NAME = 0;
    private static final int SORT_SIZE = 1;
    private static final int SORT_DATE = 2;
    private static final int SORT_TYPE = 3;

    private final File root = new File("/storage/emulated/0");
    // Pestañas dinámicas: Interno, Tarjeta SD (solo si hay una puesta),
    // Descargas, Documentos, Imágenes.
    private final List<String> tabNames = new ArrayList<>();
    private final List<File> tabDirs = new ArrayList<>();
    private File sdRoot = null;
    private String sdLabel = "Tarjeta SD";
    private String sdVolumeId = null;

    private File current;
    private boolean zipMode = false;
    private File zipFile = null;
    // Modo privilegiado de solo lectura: root (su), Shizuku (shell) o SAF
    // (carpeta concedida). rootMode = explorador privilegiado activo.
    private static final int PRIV_NONE = 0;
    private static final int PRIV_ROOT = 1;
    private static final int PRIV_SHIZUKU = 2;
    private static final int PRIV_SAF = 3;
    private boolean rootMode = false;
    private int privKind = PRIV_NONE;
    private String rootPath = "/";
    private String privBasePath = "/";
    private String privBaseLabel = "Raíz (root)";
    private PrivShell rootShell = null;
    private boolean zipFromRoot = false;
    private String zipDisplayPath = null;
    // SAF
    private Uri safTreeUri = null;
    private String safWhich = null;
    private String pendingSafWhich = null;
    private final List<SafCrumb> safStack = new ArrayList<>();

    private static class SafCrumb {
        final String docId;
        final String name;
        SafCrumb(String docId, String name) {
            this.docId = docId;
            this.name = name;
        }
    }
    private String zipPrefix = "";
    // Selector de archivos (GET_CONTENT): tocar un archivo lo devuelve
    // a la app que lo pidió en vez de abrirlo.
    private boolean pickerMode = false;
    private String pickerType = null;
    private List<ZipItem> zipAll = new ArrayList<>();
    private boolean explorerDirty = false;
    private boolean zipLoading = false;

    private List<Entry> allEntries = new ArrayList<>();
    private List<Entry> shownEntries = new ArrayList<>();
    private List<ZipItem> shownZip = new ArrayList<>();
    private final Set<String> selected = new LinkedHashSet<>();
    private List<File> clipboard = null;
    private boolean clipboardCut = false;
    private boolean showHidden = false;
    private int sortMode = SORT_NAME;
    private String filter = "";
    private boolean permissionWasMissing = false;
    private boolean currentReadable = true;
    private int loadGen = 0;
    private int filterGen = 0;
    private int zipGen = 0;
    private int currentTab = 0;
    private boolean wasSelecting = false;
    private SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    // Miniaturas e iconos reales (APK/imagen/vídeo/audio): caché en memoria
    // acotada y 2 hilos; nunca se decodifica en el hilo de la interfaz.
    private final LruCache<String, Bitmap> thumbCache =
            new LruCache<String, Bitmap>(24 * 1024 * 1024) {
                @Override protected int sizeOf(String key, Bitmap bmp) {
                    return bmp.getByteCount();
                }
            };
    private final ExecutorService thumbPool = Executors.newFixedThreadPool(3);
    private final Set<OpDialog> activeOps = new HashSet<>();
    // Las que no se pudieron generar: no se reintentan en cada repintado.
    private final Set<String> thumbFailed =
            Collections.synchronizedSet(new HashSet<>());
    private final Set<String> thumbInFlight =
            Collections.synchronizedSet(new HashSet<>());

    // Vistas
    private TextView headerTitle;
    private TextView headerSub;
    private TextView selTitle;
    private ImageButton backBtn;
    private ImageButton selCloseBtn;
    private ImageButton searchBtn;
    private ImageButton moreBtn;
    private LinearLayout titleBox;
    private LinearLayout searchRow;
    private EditText searchBox;
    private FrameLayout tabsFrame;
    private LinearLayout tabsRow;
    private View tabIndicator;
    private final List<TextView> tabViews = new ArrayList<>();
    private HorizontalScrollView breadcrumbScroll;
    private LinearLayout breadcrumbRow;
    private LinearLayout permissionBanner;
    private LinearLayout extractBar;
    private ProgressBar loadingBar;
    private ListView listView;
    private TextView emptyText;
    private FileAdapter adapter;
    private TextView fab;
    private LinearLayout selectionBar;
    private final TextView[] selActionViews = new TextView[4];
    private View sheetScrim;
    private LinearLayout bottomSheet;
    private TextView sheetTitle;
    private LinearLayout sheetRows;

    /** Al hilo de la UI, y solo si la pantalla sigue existiendo. */
    private void postUi(Runnable action) {
        main.post(() -> {
            if (!isDestroyed()) action.run();
        });
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private GradientDrawable roundedTop(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        float r = dp(radiusDp);
        d.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        return d;
    }

    private TextView makeText(String text, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private ImageButton iconButton(int res, String desc) {
        ImageButton b = new ImageButton(this);
        b.setImageResource(res);
        b.setColorFilter(TEXT);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setContentDescription(desc);
        b.setPadding(dp(12), dp(12), dp(12), dp(12));
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        return b;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("logitfiles", MODE_PRIVATE);
        sortMode = prefs.getInt("sortMode", SORT_NAME);
        showHidden = prefs.getBoolean("showHidden", false);
        detectSd();
        current = root;
        String last = prefs.getString("lastPath", null);
        if (last != null) {
            File f = new File(last);
            if (f.isDirectory() && isUnderStorage(f)
                    && androidSpecialOf(f) == null) {
                current = f;
            }
        }
        buildUi();
        updatePermissionBanner();
        refreshHeader();
        updateTabs(false);
        rebuildBreadcrumb();
        loadCurrent();
        // Al recrearse la pantalla, el archivo recibido ya se atendió.
        if (savedInstanceState == null
                || Intent.ACTION_GET_CONTENT.equals(getIntent().getAction())) {
            handleExternalIntent(getIntent());
        }
        new Thread(this::cleanTemporaryCopies).start();
    }

    /** Copias hechas solo para abrir archivos: se quitan pasado un rato. */
    private void cleanTemporaryCopies() {
        long hour = 60 * 60 * 1000L;
        FileOps.deleteOld(new File(getCacheDir(), "incoming"), 24 * hour);
        FileOps.deleteOld(new File(getCacheDir(), "rootopen"), 24 * hour);
        FileOps.deleteOld(new File(root, "Download/LogitFiles/.abiertos"), hour);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleExternalIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        File before = sdRoot;
        detectSd();
        boolean sdChanged = (before == null) != (sdRoot == null)
                || (before != null && sdRoot != null
                        && !before.getAbsolutePath().equals(sdRoot.getAbsolutePath()));
        if (sdChanged && tabsRow != null) {
            rebuildTabs();
            if (sdRoot == null && current != null
                    && !current.getAbsolutePath().startsWith(root.getAbsolutePath())
                    && !zipMode && !rootMode) {
                navigate(root);
            } else if (!zipMode && !rootMode) {
                updateTabs(false);
                rebuildBreadcrumb();
                refreshHeader();
            }
        }
        boolean missing = !hasAllFilesAccess();
        updatePermissionBanner();
        if (permissionWasMissing && !missing && !zipMode && !rootMode) loadCurrent();
        permissionWasMissing = missing;
    }

    @Override
    protected void onDestroy() {
        for (OpDialog op : new ArrayList<>(activeOps)) op.dismiss();
        thumbPool.shutdownNow();
        if (rootShell != null) {
            rootShell.close();
            rootShell = null;
        }
        super.onDestroy();
    }

    private void buildUi() {
        FrameLayout rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(BG);
        // Con targetSdk 35 Android dibuja edge-to-edge bajo las barras del
        // sistema: sin esto la cabecera choca con la hora/batería. El
        // padding del raíz baja todo (cabecera, permiso, visor ZIP) bajo la
        // barra de estado (+4dp de aire) y levanta FAB, barra de selección
        // y hoja inferior sobre la barra de navegación/gestos.
        rootFrame.setOnApplyWindowInsetsListener((v, insets) -> {
            int left;
            int top;
            int right;
            int bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                left = bars.left;
                top = bars.top;
                right = bars.right;
                bottom = bars.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(left, top + dp(4), right, bottom);
            return insets;
        });

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        rootFrame.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---- Cabecera limpia: título + ruta, solo Buscar y ⋮ ----
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(8), dp(10), dp(4), dp(2));
        backBtn = iconButton(R.drawable.ic_back, "Atrás");
        backBtn.setVisibility(View.GONE);
        backBtn.setOnClickListener(v -> onBackPressed());
        header.addView(backBtn);
        selCloseBtn = iconButton(R.drawable.ic_close, "Cerrar selección");
        selCloseBtn.setVisibility(View.GONE);
        selCloseBtn.setOnClickListener(v -> clearSelection());
        header.addView(selCloseBtn);
        titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setPadding(dp(10), 0, dp(4), 0);
        headerTitle = makeText("LogitFiles", 21, TEXT, true);
        headerTitle.setSingleLine(true);
        headerTitle.setEllipsize(TextUtils.TruncateAt.END);
        headerSub = makeText("", 12, MUTED, false);
        headerSub.setSingleLine(true);
        headerSub.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        titleBox.addView(headerTitle);
        titleBox.addView(headerSub);
        header.addView(titleBox, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        selTitle = makeText("", 18, TEXT, true);
        selTitle.setPadding(dp(10), 0, dp(4), 0);
        selTitle.setVisibility(View.GONE);
        header.addView(selTitle, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        searchBtn = iconButton(R.drawable.ic_search, "Buscar");
        searchBtn.setOnClickListener(v -> showSearch(true));
        header.addView(searchBtn);
        moreBtn = iconButton(R.drawable.ic_more, "Más opciones");
        moreBtn.setOnClickListener(this::showMoreMenu);
        header.addView(moreBtn);
        column.addView(header);

        // ---- Buscador desplegable ----
        searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        searchRow.setPadding(dp(16), dp(4), dp(8), dp(4));
        searchRow.setVisibility(View.GONE);
        searchBox = new EditText(this);
        searchBox.setHint("Buscar aquí");
        searchBox.setHintTextColor(MUTED);
        searchBox.setTextColor(TEXT);
        searchBox.setTextSize(15);
        searchBox.setSingleLine(true);
        searchBox.setBackground(rounded(CARD, 14));
        searchBox.setPadding(dp(14), dp(10), dp(14), dp(10));
        searchBox.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                filter = s.toString().trim().toLowerCase(Locale.ROOT);
                if (zipMode) refreshZipShown();
                else applyFilterAsync();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        searchRow.addView(searchBox, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ImageButton closeSearch = iconButton(R.drawable.ic_close, "Cerrar buscador");
        closeSearch.setOnClickListener(v -> showSearch(false));
        searchRow.addView(closeSearch);
        column.addView(searchRow);

        // ---- Pestañas con indicador deslizante ----
        tabsFrame = new FrameLayout(this);
        tabsRow = new LinearLayout(this);
        tabsRow.setOrientation(LinearLayout.HORIZONTAL);
        rebuildTabs();
        tabsFrame.addView(tabsRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        tabIndicator = new View(this);
        tabIndicator.setBackground(rounded(ACCENT_TEXT, 2));
        FrameLayout.LayoutParams indLp = new FrameLayout.LayoutParams(dp(40), dp(3));
        indLp.gravity = Gravity.BOTTOM | Gravity.START;
        tabsFrame.addView(tabIndicator, indLp);
        tabsFrame.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> {
            if (r - l != orr - ol) positionIndicator(false);
        });
        column.addView(tabsFrame);

        // ---- Breadcrumb en chips ----
        breadcrumbScroll = new HorizontalScrollView(this);
        breadcrumbScroll.setHorizontalScrollBarEnabled(false);
        breadcrumbRow = new LinearLayout(this);
        breadcrumbRow.setOrientation(LinearLayout.HORIZONTAL);
        breadcrumbRow.setPadding(dp(12), dp(6), dp(12), dp(6));
        breadcrumbScroll.addView(breadcrumbRow);
        column.addView(breadcrumbScroll);

        // ---- Aviso de permiso (solo si falta) ----
        permissionBanner = new LinearLayout(this);
        permissionBanner.setOrientation(LinearLayout.VERTICAL);
        permissionBanner.setBackground(rounded(Color.parseColor("#3A2E12"), 14));
        permissionBanner.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams bannerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bannerLp.setMargins(dp(16), dp(4), dp(16), dp(4));
        permissionBanner.setLayoutParams(bannerLp);
        permissionBanner.addView(makeText(
                "LogitFiles necesita el permiso de acceso a todos los archivos "
                        + "para mostrar el almacenamiento interno.", 14, TEXT, false));
        Button grant = new Button(this);
        grant.setText("Dar permiso");
        grant.setTextColor(TEXT);
        grant.setAllCaps(false);
        grant.setBackground(rounded(ACCENT, 12));
        grant.setOnClickListener(v -> requestAllFilesAccess());
        LinearLayout.LayoutParams grantLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        grantLp.topMargin = dp(8);
        permissionBanner.addView(grant, grantLp);
        column.addView(permissionBanner);

        // ---- Botón Extraer (solo visor ZIP, bien visible) ----
        extractBar = new LinearLayout(this);
        extractBar.setOrientation(LinearLayout.HORIZONTAL);
        extractBar.setPadding(dp(16), dp(4), dp(16), dp(8));
        extractBar.setVisibility(View.GONE);
        Button extractBtn = new Button(this);
        extractBtn.setText("Extraer");
        extractBtn.setTextColor(TEXT);
        extractBtn.setTextSize(15);
        extractBtn.setTypeface(Typeface.DEFAULT_BOLD);
        extractBtn.setAllCaps(false);
        extractBtn.setBackground(rounded(ACCENT, 14));
        extractBtn.setMinHeight(dp(50));
        extractBtn.setOnClickListener(v -> showExtractOptions());
        extractBar.addView(extractBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.addView(extractBar);

        loadingBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        loadingBar.setIndeterminate(true);
        loadingBar.setVisibility(View.GONE);
        column.addView(loadingBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        // ---- Lista ----
        FrameLayout listFrame = new FrameLayout(this);
        listView = new ListView(this);
        listView.setDivider(new android.graphics.drawable.ColorDrawable(DIVIDER));
        listView.setDividerHeight(1);
        listView.setPadding(0, dp(2), 0, dp(96));
        listView.setClipToPadding(false);
        listView.setVerticalScrollBarEnabled(false);
        adapter = new FileAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, position, id) -> onRowClick(position));
        listView.setOnItemLongClickListener((parent, view, position, id) -> {
            onRowLongClick(position);
            return true;
        });
        listFrame.addView(listView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        emptyText = makeText("", 15, MUTED, false);
        emptyText.setGravity(Gravity.CENTER);
        emptyText.setPadding(dp(32), dp(32), dp(32), dp(32));
        emptyText.setVisibility(View.GONE);
        listFrame.addView(emptyText, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));
        column.addView(listFrame, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        // ---- Barra inferior de selección (solo en selección) ----
        selectionBar = new LinearLayout(this);
        selectionBar.setOrientation(LinearLayout.HORIZONTAL);
        selectionBar.setBackgroundColor(SURFACE);
        selectionBar.setPadding(dp(8), dp(6), dp(8), dp(10));
        selectionBar.setVisibility(View.GONE);
        for (int i = 0; i < selActionViews.length; i++) {
            selActionViews[i] = selectionAction("", TEXT, v -> {});
            selectionBar.addView(selActionViews[i]);
        }
        refreshSelectionBar();
        FrameLayout.LayoutParams selLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        selLp.gravity = Gravity.BOTTOM;
        rootFrame.addView(selectionBar, selLp);

        // ---- FAB redondo «+» ----
        fab = makeText("+", 30, Color.WHITE, false);
        fab.setGravity(Gravity.CENTER);
        GradientDrawable fabBg = new GradientDrawable();
        fabBg.setShape(GradientDrawable.OVAL);
        fabBg.setColor(ACCENT);
        fab.setBackground(fabBg);
        fab.setElevation(dp(6));
        fab.setContentDescription("Crear o pegar");
        fab.setOnClickListener(v -> showFabSheet());
        FrameLayout.LayoutParams fabLp = new FrameLayout.LayoutParams(dp(58), dp(58));
        fabLp.gravity = Gravity.BOTTOM | Gravity.END;
        fabLp.setMargins(0, 0, dp(20), dp(22));
        rootFrame.addView(fab, fabLp);

        // ---- Hoja inferior ----
        sheetScrim = new View(this);
        sheetScrim.setBackgroundColor(Color.parseColor("#99000000"));
        sheetScrim.setVisibility(View.GONE);
        sheetScrim.setOnClickListener(v -> hideSheet());
        rootFrame.addView(sheetScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        bottomSheet = new LinearLayout(this);
        bottomSheet.setOrientation(LinearLayout.VERTICAL);
        bottomSheet.setBackground(roundedTop(SURFACE, 22));
        bottomSheet.setPadding(dp(8), dp(10), dp(8), dp(18));
        bottomSheet.setVisibility(View.GONE);
        View handle = new View(this);
        handle.setBackground(rounded(Color.parseColor("#3A4050"), 2));
        LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(dp(40), dp(4));
        handleLp.gravity = Gravity.CENTER_HORIZONTAL;
        handleLp.bottomMargin = dp(10);
        bottomSheet.addView(handle, handleLp);
        sheetTitle = makeText("", 16, TEXT, true);
        sheetTitle.setPadding(dp(16), 0, dp(16), dp(6));
        bottomSheet.addView(sheetTitle);
        sheetRows = new LinearLayout(this);
        sheetRows.setOrientation(LinearLayout.VERTICAL);
        // Con scroll: en horizontal no caben todas las opciones.
        ScrollView sheetScroll = new ScrollView(this);
        sheetScroll.addView(sheetRows);
        bottomSheet.addView(sheetScroll);
        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sheetLp.gravity = Gravity.BOTTOM;
        rootFrame.addView(bottomSheet, sheetLp);

        setContentView(rootFrame);
        rootFrame.requestApplyInsets();
    }

    private TextView selectionAction(String label, int color, View.OnClickListener click) {
        TextView t = makeText(label, 14, color, true);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(52));
        t.setOnClickListener(click);
        t.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return t;
    }

    /** En root no hay mover/borrar: solo comprimir, copiar fuera y propiedades. */
    private void refreshSelectionBar() {
        if (selActionViews[0] == null) return;
        if (rootMode && privKind == PRIV_SHIZUKU) {
            setSelAction(0, "Comprimir", ACCENT_TEXT, v -> askCompress());
            setSelAction(1, "Copiar a\nDescargas", TEXT,
                    v -> copyRootSelectedToDownloads());
            setSelAction(2, "Borrar", DANGER, v -> askPrivDelete());
            setSelAction(3, "Todo", TEXT, v -> selectAllShown());
        } else if (rootMode) {
            setSelAction(0, "Comprimir", ACCENT_TEXT, v -> askCompress());
            setSelAction(1, "Copiar a\nDescargas", TEXT,
                    v -> copyRootSelectedToDownloads());
            setSelAction(2, "Propiedades", TEXT, v -> showProperties());
            setSelAction(3, "Todo", TEXT, v -> selectAllShown());
        } else {
            setSelAction(0, "Comprimir", ACCENT_TEXT, v -> askCompress());
            setSelAction(1, "Copiar", TEXT, v -> setClipboard(false));
            setSelAction(2, "Mover", TEXT, v -> setClipboard(true));
            setSelAction(3, "Borrar", DANGER, v -> askDelete());
        }
    }

    private void setSelAction(int i, String label, int color, View.OnClickListener click) {
        selActionViews[i].setText(label);
        selActionViews[i].setTextColor(color);
        selActionViews[i].setTextSize(label.contains("\n") ? 12 : 14);
        selActionViews[i].setOnClickListener(click);
    }

    private void selectAllShown() {
        for (Entry e : shownEntries) selected.add(entryKey(e));
        refreshHeader();
        adapter.notifyDataSetChanged();
    }

    // ---------- Permiso de todos los archivos ----------
    private boolean hasAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void updatePermissionBanner() {
        if (permissionBanner != null) {
            permissionBanner.setVisibility(
                    !zipMode && !rootMode && !hasAllFilesAccess() ? View.VISIBLE : View.GONE);
        }
    }

    private void requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(new Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (ActivityNotFoundException e) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (ActivityNotFoundException e2) {
                    toast("Ajustes > Aplicaciones > LogitFiles > Permisos");
                }
            }
        } else {
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        updatePermissionBanner();
        if (!zipMode && !rootMode) loadCurrent();
    }

    // ---------- Cabecera, pestañas, breadcrumb, buscador ----------
    private void refreshHeader() {
        boolean selecting = !selected.isEmpty() && !zipMode;
        selCloseBtn.setVisibility(selecting ? View.VISIBLE : View.GONE);
        selTitle.setVisibility(selecting ? View.VISIBLE : View.GONE);
        titleBox.setVisibility(selecting ? View.GONE : View.VISIBLE);
        searchBtn.setVisibility(selecting ? View.GONE : View.VISIBLE);
        backBtn.setVisibility((zipMode || rootMode) && !selecting
                ? View.VISIBLE : View.GONE);
        if (selecting) {
            selTitle.setText(selected.size()
                    + (selected.size() == 1 ? " seleccionado" : " seleccionados"));
        } else if (zipMode) {
            headerTitle.setText(zipFile.getName());
            headerSub.setText(zipPrefix.isEmpty()
                    ? "Archivo ZIP · " + zipAll.size() + " elementos"
                    : zipPrefix);
        } else if (rootMode) {
            headerTitle.setText(privKind == PRIV_ROOT
                    ? "Raíz (root)"
                    : privBaseLabel + (privKind == PRIV_SHIZUKU ? " (Shizuku)" : ""));
            headerSub.setText((privKind == PRIV_SHIZUKU ? "" : "Solo lectura · ")
                    + privDisplayPath());
        } else {
            headerTitle.setText("LogitFiles");
            if (sdRoot != null && current.equals(sdRoot)) {
                headerSub.setText(sdLabel + " · " + humanSize(sdRoot.getUsableSpace())
                        + " libres de " + humanSize(sdRoot.getTotalSpace()));
            } else if (sdRoot != null
                    && current.getAbsolutePath().startsWith(sdRoot.getAbsolutePath() + "/")) {
                headerSub.setText(current.getAbsolutePath()
                        .replace(sdRoot.getAbsolutePath(), sdLabel));
            } else {
                headerSub.setText(current.equals(root)
                        ? "Almacenamiento interno"
                        : current.getAbsolutePath().replace(root.getAbsolutePath(), "Interno"));
            }
        }
        if (selecting != wasSelecting) {
            View fading = selecting ? selTitle : titleBox;
            fading.setAlpha(0f);
            fading.animate().alpha(1f).setDuration(180).start();
            wasSelecting = selecting;
        }
        selectionBar.setVisibility(selecting ? View.VISIBLE : View.GONE);
        refreshSelectionBar();
        fab.setVisibility(!selecting && !zipMode
                && (!rootMode || privKind == PRIV_SHIZUKU) ? View.VISIBLE : View.GONE);
        extractBar.setVisibility(zipMode ? View.VISIBLE : View.GONE);
        tabsFrame.setVisibility(zipMode || rootMode ? View.GONE : View.VISIBLE);
        updatePermissionBanner();
    }

    // ---------- Tarjeta SD ----------
    private void detectSd() {
        sdRoot = null;
        sdLabel = "Tarjeta SD";
        sdVolumeId = null;
        try {
            StorageManager sm = (StorageManager) getSystemService(STORAGE_SERVICE);
            if (sm != null) {
                for (StorageVolume vol : sm.getStorageVolumes()) {
                    if (!vol.isRemovable()) continue;
                    if (!Environment.MEDIA_MOUNTED.equals(vol.getState())) continue;
                    File dir = null;
                    if (Build.VERSION.SDK_INT >= 30) dir = vol.getDirectory();
                    if (dir == null) dir = sdDirFromExternalFilesDirs();
                    if (dir == null || !dir.isDirectory()) continue;
                    sdRoot = dir;
                    sdVolumeId = vol.getUuid();
                    String desc = vol.getDescription(this);
                    if (desc != null && !desc.trim().isEmpty()
                            && desc.trim().length() <= 24) {
                        sdLabel = desc.trim();
                    }
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        // Respaldo: /storage/XXXX-XXXX (sin emulated ni self)
        File[] vols = new File("/storage").listFiles();
        if (vols != null) {
            for (File v : vols) {
                String name = v.getName();
                if (v.isDirectory() && name.matches("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")) {
                    sdRoot = v;
                    sdVolumeId = name;
                    return;
                }
            }
        }
    }

    private File sdDirFromExternalFilesDirs() {
        File[] dirs = getExternalFilesDirs(null);
        if (dirs == null) return null;
        for (File d : dirs) {
            if (d == null) continue;
            String path = d.getAbsolutePath();
            int idx = path.indexOf("/Android/data/");
            if (idx <= 0) continue;
            File vol = new File(path.substring(0, idx));
            if (!vol.getAbsolutePath().equals(root.getAbsolutePath())
                    && vol.isDirectory()) {
                return vol;
            }
        }
        return null;
    }

    private boolean isUnderStorage(File f) {
        String path = f.getAbsolutePath();
        if (path.equals(root.getAbsolutePath())
                || path.startsWith(root.getAbsolutePath() + "/")) return true;
        return sdRoot != null && (path.equals(sdRoot.getAbsolutePath())
                || path.startsWith(sdRoot.getAbsolutePath() + "/"));
    }

    private void rebuildTabs() {
        tabNames.clear();
        tabDirs.clear();
        tabNames.add("Interno");
        tabDirs.add(root);
        if (sdRoot != null) {
            tabNames.add(sdLabel);
            tabDirs.add(sdRoot);
        }
        tabNames.add("Descargas");
        tabDirs.add(new File(root, "Download"));
        tabNames.add("Documentos");
        tabDirs.add(new File(root, "Documents"));
        tabNames.add("Imágenes");
        tabDirs.add(new File(root, "Pictures"));
        if (tabsRow == null) return;
        tabsRow.removeAllViews();
        tabViews.clear();
        for (int i = 0; i < tabNames.size(); i++) {
            final int index = i;
            TextView tab = makeText(tabNames.get(i), 14, MUTED, false);
            tab.setGravity(Gravity.CENTER);
            tab.setSingleLine(true);
            tab.setEllipsize(TextUtils.TruncateAt.END);
            tab.setMinHeight(dp(48));
            tab.setOnClickListener(v -> goToTab(index));
            tabViews.add(tab);
            tabsRow.addView(tab, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, 1));
        }
    }

    private File tabDir(int index) {
        return tabDirs.get(index);
    }

    private int tabForCurrent() {
        String path = current.getAbsolutePath();
        int best = 0;
        int bestLen = -1;
        for (int i = 0; i < tabDirs.size(); i++) {
            String dir = tabDir(i).getAbsolutePath();
            if ((path.equals(dir) || path.startsWith(dir + "/")) && dir.length() > bestLen) {
                best = i;
                bestLen = dir.length();
            }
        }
        return best;
    }

    private void updateTabs(boolean animate) {
        currentTab = tabForCurrent();
        for (int i = 0; i < tabViews.size(); i++) {
            boolean active = i == currentTab;
            tabViews.get(i).setTextColor(active ? TEXT : MUTED);
            tabViews.get(i).setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
        positionIndicator(animate);
    }

    private void positionIndicator(boolean animate) {
        if (tabsFrame.getWidth() == 0 || tabNames.isEmpty()) return;
        int tabW = tabsFrame.getWidth() / tabNames.size();
        ViewGroup.LayoutParams lp = tabIndicator.getLayoutParams();
        lp.width = Math.max(dp(24), tabW - dp(44));
        tabIndicator.setLayoutParams(lp);
        float x = currentTab * tabW + (tabW - lp.width) / 2f;
        if (animate) {
            tabIndicator.animate().translationX(x).setDuration(220).start();
        } else {
            tabIndicator.setTranslationX(x);
        }
    }

    private void goToTab(int index) {
        if (rootMode || zipMode) return;
        File dir = tabDir(index);
        boolean isSd = sdRoot != null && dir.equals(sdRoot);
        if (isSd && !hasAllFilesAccess()) {
            // Sin el permiso de todos los archivos, la tarjeta se abre con
            // la concesión del selector del sistema (se recuerda).
            Uri persisted = persistedSafUri("sd");
            if (persisted != null) {
                enterSaf("sd", persisted);
            } else {
                showSdGrantDialog();
            }
            return;
        }
        if (!dir.exists()) {
            if (isSd || (!dir.mkdirs() && !dir.exists())) {
                toast("No se pudo abrir «" + tabNames.get(index) + "»");
                return;
            }
        }
        navigate(dir);
    }

    private void showSdGrantDialog() {
        new AlertDialog.Builder(this)
                .setTitle(sdLabel)
                .setMessage("Para trabajar con la tarjeta SD hace falta "
                        + "conceder el acceso una vez. Se puede dar el permiso "
                        + "de acceso a todos los archivos o conceder la "
                        + "tarjeta en el selector del sistema.")
                .setPositiveButton("Dar permiso", (d, w) -> requestAllFilesAccess())
                .setNeutralButton("Conceder tarjeta", (d, w) -> launchSafGrant("sd"))
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private TextView chip(String label, boolean active, View.OnClickListener click) {
        TextView c = makeText(label, 13, active ? ACCENT_TEXT : MUTED, active);
        c.setBackground(rounded(active ? SELECTED_BG : CARD, 16));
        c.setPadding(dp(12), dp(7), dp(12), dp(7));
        c.setSingleLine(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(6), 0);
        c.setLayoutParams(lp);
        c.setOnClickListener(click);
        return c;
    }

    private void rebuildBreadcrumb() {
        breadcrumbRow.removeAllViews();
        if (zipMode) {
            breadcrumbRow.addView(chip(zipFile.getName(), zipPrefix.isEmpty(),
                    v -> setZipPrefix("")));
            if (!zipPrefix.isEmpty()) {
                String[] parts = zipPrefix.split("/");
                StringBuilder acc = new StringBuilder();
                for (int i = 0; i < parts.length; i++) {
                    if (parts[i].isEmpty()) continue;
                    acc.append(parts[i]).append("/");
                    final String target = acc.toString();
                    breadcrumbRow.addView(chip(parts[i], i == parts.length - 1,
                            v -> setZipPrefix(target)));
                }
            }
        } else if (rootMode && privKind == PRIV_SAF) {
            breadcrumbRow.addView(chip("Salir a Interno", false, v -> exitRoot()));
            for (int i = 0; i < safStack.size(); i++) {
                final int index = i;
                breadcrumbRow.addView(chip(safStack.get(i).name,
                        i == safStack.size() - 1, v -> navigateSafTo(index)));
            }
        } else if (rootMode) {
            breadcrumbRow.addView(chip("Salir a Interno", false, v -> exitRoot()));
            breadcrumbRow.addView(chip(privBaseLabel, rootPath.equals(privBasePath),
                    v -> navigateRoot(privBasePath)));
            String rel = rootPath.equals(privBasePath) ? ""
                    : rootPath.substring(privBasePath.length());
            if (rel.startsWith("/")) rel = rel.substring(1);
            if (!rel.isEmpty()) {
                String[] parts = rel.split("/");
                StringBuilder acc = new StringBuilder(privBasePath.equals("/")
                        ? "" : privBasePath);
                for (int i = 0; i < parts.length; i++) {
                    acc.append("/").append(parts[i]);
                    final String target = acc.toString();
                    breadcrumbRow.addView(chip(parts[i], i == parts.length - 1,
                            v -> navigateRoot(target)));
                }
            }
        } else {
            boolean inSd = sdRoot != null
                    && (current.equals(sdRoot) || current.getAbsolutePath()
                            .startsWith(sdRoot.getAbsolutePath() + "/"));
            File base = inSd ? sdRoot : root;
            breadcrumbRow.addView(chip(inSd ? sdLabel : "Interno",
                    current.equals(base), v -> navigate(base)));
            String rel = current.getAbsolutePath().substring(
                    Math.min(base.getAbsolutePath().length(),
                            current.getAbsolutePath().length()));
            if (rel.startsWith("/")) rel = rel.substring(1);
            if (!rel.isEmpty()) {
                String[] parts = rel.split("/");
                File acc = base;
                for (int i = 0; i < parts.length; i++) {
                    acc = new File(acc, parts[i]);
                    final File target = acc;
                    breadcrumbRow.addView(chip(parts[i], i == parts.length - 1,
                            v -> navigate(target)));
                }
            }
        }
        breadcrumbScroll.post(() ->
                breadcrumbScroll.fullScroll(View.FOCUS_RIGHT));
    }

    private void showSearch(boolean show) {
        if (show) {
            searchRow.setVisibility(View.VISIBLE);
            searchRow.setAlpha(0f);
            searchRow.animate().alpha(1f).setDuration(160).start();
            searchBox.requestFocus();
            InputMethodManager imm = (InputMethodManager)
                    getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(searchBox, InputMethodManager.SHOW_IMPLICIT);
        } else {
            searchBox.setText("");
            filter = "";
            searchRow.setVisibility(View.GONE);
            InputMethodManager imm = (InputMethodManager)
                    getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(searchBox.getWindowToken(), 0);
            if (zipMode) refreshZipShown();
            else applyFilterAsync();
        }
    }

    // ---------- Navegación y listado (segundo plano) ----------
    private void navigate(File dir) {
        if (rootMode || zipMode) return;
        String which = androidSpecialOf(dir);
        if (which != null) {
            openAndroidSpecial(which);
            return;
        }
        current = dir;
        selected.clear();
        if (searchRow.getVisibility() == View.VISIBLE) showSearch(false);
        filter = "";
        prefs.edit().putString("lastPath", dir.getAbsolutePath()).apply();
        refreshHeader();
        updateTabs(true);
        rebuildBreadcrumb();
        loadCurrent();
    }

    @Override
    public void onBackPressed() {
        if (bottomSheet.getVisibility() == View.VISIBLE) {
            hideSheet();
        } else if (!selected.isEmpty()) {
            clearSelection();
        } else if (searchRow.getVisibility() == View.VISIBLE) {
            showSearch(false);
        } else if (zipMode) {
            if (!zipPrefix.isEmpty()) {
                String trimmed = zipPrefix.substring(0, zipPrefix.length() - 1);
                int slash = trimmed.lastIndexOf('/');
                setZipPrefix(slash >= 0 ? trimmed.substring(0, slash + 1) : "");
            } else {
                exitZip();
            }
        } else if (rootMode && privKind == PRIV_SAF) {
            if (safStack.size() > 1) navigateSafTo(safStack.size() - 2);
            else exitRoot();
        } else if (rootMode) {
            if (rootPath.equals(privBasePath)) {
                exitRoot();
            } else {
                int slash = rootPath.lastIndexOf('/');
                String parent = slash <= 0 ? "/" : rootPath.substring(0, slash);
                navigateRoot(parent.length() < privBasePath.length()
                        ? privBasePath : parent);
            }
        } else if (sdRoot != null && current.equals(sdRoot)) {
            navigate(root);
        } else if (current.getParentFile() != null
                && isUnderStorage(current.getParentFile())
                && !current.equals(root)) {
            navigate(current.getParentFile());
        } else {
            super.onBackPressed();
        }
    }

    private void refreshCurrent() {
        if (rootMode && !zipMode) loadRootCurrent();
        else if (!zipMode) loadCurrent();
    }

    private void loadCurrent() {
        if (rootMode || zipMode) return;
        final File dir = current;
        final int gen = ++loadGen;
        filterGen++; // descarta filtros pendientes de la carpeta anterior
        final boolean hidden = showHidden;
        final int sort = sortMode;
        final String activeFilter = filter;
        loadingBar.setVisibility(View.VISIBLE);
        new Thread(() -> {
            File[] files = null;
            try {
                files = dir.listFiles();
            } catch (SecurityException ignored) {
            }
            final boolean readable = files != null;
            List<Entry> entries = new ArrayList<>(files == null ? 0 : files.length);
            if (files != null) {
                SimpleDateFormat fmt = new SimpleDateFormat("dd/MM/yyyy", new Locale("es", "ES"));
                for (File f : files) {
                    String name = f.getName();
                    if (!hidden && name.startsWith(".")) continue;
                    entries.add(makeEntry(f, name, fmt));
                }
                sortEntries(entries, sort);
            }
            List<Entry> shown = filterEntries(entries, activeFilter);
            postUi(() -> {
                if (gen != loadGen || zipMode) return;
                loadingBar.setVisibility(View.GONE);
                currentReadable = readable;
                showLoaded(entries, shown, activeFilter);
            });
        }).start();
    }

    private Entry makeEntry(File f, String name, SimpleDateFormat fmt) {
        Entry e = new Entry();
        e.file = f;
        e.name = name;
        e.nameLower = name.toLowerCase(Locale.ROOT);
        e.dir = f.isDirectory();
        e.size = e.dir ? 0 : f.length();
        e.modified = f.lastModified();
        String date = fmt.format(new Date(e.modified));
        if (e.dir) {
            String[] kids = null;
            try { kids = f.list(); } catch (Exception ignored) {}
            e.sub = kids == null ? "Carpeta · " + date
                    : "Carpeta · " + kids.length
                            + (kids.length == 1 ? " elemento · " : " elementos · ")
                            + date;
        } else if (isZipName(name)) {
            e.sub = "ZIP · " + humanSize(e.size) + " · " + date;
        } else {
            e.sub = humanSize(e.size) + " · " + date;
        }
        fillEntryIcon(e);
        return e;
    }

    private void fillEntryIcon(Entry e) {
        if (e.dir) {
            e.iconRes = R.drawable.ic_folder;
            e.tint = Color.parseColor("#F5C542");
            e.iconBg = Color.parseColor("#2E2A18");
            return;
        }
        String ext = extensionOf(e.name);
        e.iconRes = R.drawable.ic_file;
        e.tint = MUTED;
        e.iconBg = CARD;
        if (ext.equals("zip")) {
            e.iconRes = R.drawable.ic_zip;
            e.tint = ACCENT_TEXT;
            e.iconBg = Color.parseColor("#123332");
        } else if (isOneOf(ext, "jpg", "jpeg", "png", "gif", "webp", "heic", "bmp")) {
            e.iconRes = R.drawable.ic_image;
            e.tint = Color.parseColor("#C084FC");
            e.iconBg = Color.parseColor("#2A1E3A");
        } else if (isOneOf(ext, "mp3", "wav", "ogg", "opus", "flac", "m4a")) {
            e.iconRes = R.drawable.ic_audio;
            e.tint = Color.parseColor("#F472B6");
            e.iconBg = Color.parseColor("#331E2A");
        } else if (isOneOf(ext, "mp4", "mkv", "webm", "avi", "mov")) {
            e.iconRes = R.drawable.ic_video;
            e.tint = Color.parseColor("#F87171");
            e.iconBg = Color.parseColor("#331E1E");
        } else if (ext.equals("apk") || ext.equals("apks") || ext.equals("xapk")) {
            e.iconRes = R.drawable.ic_apk;
            e.tint = Color.parseColor("#4ADE80");
            e.iconBg = Color.parseColor("#1A2E20");
        } else if (isOneOf(ext, "7z", "rar", "tar", "gz", "xz", "bz2", "tgz")) {
            e.iconRes = R.drawable.ic_archive;
            e.tint = Color.parseColor("#FBBF24");
            e.iconBg = Color.parseColor("#2E2A18");
        } else if (ext.equals("pdf")) {
            e.iconRes = R.drawable.ic_doc;
            e.tint = Color.parseColor("#F87171");
            e.iconBg = Color.parseColor("#331E1E");
        } else if (isOneOf(ext, "doc", "docx", "odt", "rtf", "xls", "xlsx",
                "ppt", "pptx", "csv")) {
            e.iconRes = R.drawable.ic_doc;
            e.tint = Color.parseColor("#60A5FA");
            e.iconBg = Color.parseColor("#1A2638");
        } else if (isOneOf(ext, "txt", "md", "log", "ini", "cfg", "json",
                "xml", "html", "htm", "css", "js", "java", "kt", "py",
                "rs", "c", "cpp", "h", "sh", "lua")) {
            e.iconRes = R.drawable.ic_code;
            e.tint = Color.parseColor("#38BDF8");
            e.iconBg = Color.parseColor("#12262E");
        } else if (isOneOf(ext, "iso", "img", "bin", "dat", "obb")) {
            e.tint = Color.parseColor("#A78BFA");
            e.iconBg = Color.parseColor("#241E3A");
        }
    }

    private void sortEntries(List<Entry> entries, int sort) {
        Collections.sort(entries, (a, b) -> {
            if (a.dir != b.dir) return a.dir ? -1 : 1;
            if (sort == SORT_SIZE && !a.dir && a.size != b.size) {
                return Long.compare(b.size, a.size);
            }
            if (sort == SORT_DATE && a.modified != b.modified) {
                return Long.compare(b.modified, a.modified);
            }
            if (sort == SORT_TYPE) {
                int c = extensionOf(a.name).compareTo(extensionOf(b.name));
                if (c != 0) return c;
            }
            return a.nameLower.compareTo(b.nameLower);
        });
    }

    private List<Entry> filterEntries(List<Entry> entries, String activeFilter) {
        if (activeFilter.isEmpty()) return new ArrayList<>(entries);
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            if (e.nameLower.contains(activeFilter)) out.add(e);
        }
        return out;
    }

    private void showLoaded(List<Entry> entries, List<Entry> shown, String usedFilter) {
        filterGen++; // un filtro pendiente sería sobre la carpeta anterior
        allEntries = entries;
        shownEntries = shown;
        adapter.notifyDataSetChanged();
        updateEmpty();
        if (!usedFilter.equals(filter)) applyFilterAsync(); // se escribió mientras cargaba
    }

    private void applyFilterAsync() {
        final List<Entry> snapshot = allEntries;
        final String activeFilter = filter;
        final int gen = ++filterGen;
        new Thread(() -> {
            List<Entry> shown = filterEntries(snapshot, activeFilter);
            postUi(() -> {
                if (gen != filterGen || zipMode) return;
                shownEntries = shown;
                adapter.notifyDataSetChanged();
                updateEmpty();
            });
        }).start();
    }

    private void updateEmpty() {
        int count = zipMode ? shownZip.size() : shownEntries.size();
        if (count > 0) {
            emptyText.setVisibility(View.GONE);
            return;
        }
        emptyText.setVisibility(View.VISIBLE);
        if (zipMode) {
            emptyText.setText(filter.isEmpty()
                    ? "Este ZIP está vacío" : "Nada coincide con la búsqueda");
        } else if (rootMode && !currentReadable) {
            emptyText.setText("No se puede leer esta carpeta.");
        } else if (!currentReadable) {
            emptyText.setText(hasAllFilesAccess()
                    ? "No se puede leer esta carpeta."
                    : "Sin permiso de acceso a los archivos.");
        } else {
            emptyText.setText(filter.isEmpty()
                    ? "Carpeta vacía" : "Nada coincide con la búsqueda");
        }
    }

    // ---------- Selección ----------
    private void onRowClick(int position) {
        if (zipMode) {
            if (position >= shownZip.size()) return;
            ZipItem item = shownZip.get(position);
            if (item.dir) setZipPrefix(item.path);
            else showZipItemMenu(item);
            return;
        }
        if (position >= shownEntries.size()) return;
        Entry e = shownEntries.get(position);
        if (pickerMode && !rootMode && !e.dir) {
            pickerReturn(e.file);
            return;
        }
        if (!selected.isEmpty()) {
            toggleSelected(e);
        } else if (rootMode) {
            if (e.dir && privKind == PRIV_SAF) {
                openSafFolder(e);
            } else if (e.dir) {
                navigateRoot(e.file.getAbsolutePath());
            } else if (e.special) {
                toast("Archivo especial del sistema: no se puede abrir.");
            } else if (isZipName(e.name)) {
                openRootFile(e, true);
            } else {
                openRootFile(e, false);
            }
        } else if (e.dir) {
            navigate(e.file);
        } else if (isZipName(e.name)) {
            openZip(e.file);
        } else {
            openFile(e.file);
        }
    }

    private void openSafFolder(Entry e) {
        safStack.add(new SafCrumb(e.safId, e.name));
        navigateSafTo(safStack.size() - 1);
    }

    private void onRowLongClick(int position) {
        if (zipMode) {
            if (position < shownZip.size()) showZipItemMenu(shownZip.get(position));
        } else if (position < shownEntries.size()) {
            toggleSelected(shownEntries.get(position));
        }
    }

    private String entryKey(Entry e) {
        return e.safId != null ? "saf:" + e.safId : e.file.getAbsolutePath();
    }

    private void toggleSelected(Entry e) {
        String path = entryKey(e);
        if (!selected.remove(path)) selected.add(path);
        refreshHeader();
        adapter.notifyDataSetChanged();
    }

    private void clearSelection() {
        selected.clear();
        refreshHeader();
        adapter.notifyDataSetChanged();
    }

    private List<File> selectedFiles() {
        List<File> out = new ArrayList<>();
        for (String p : selected) out.add(new File(p));
        return out;
    }

    // ---------- Menús y hoja inferior ----------
    /** Menú ⋮ de un elemento (modo normal), por elemento. */
    private void showItemMenu(Entry e) {
        List<SheetAction> actions = new ArrayList<>();
        actions.add(new SheetAction(e.dir ? "Abrir carpeta" : "Abrir", e.name,
                () -> {
                    clearSelection();
                    int idx = shownEntries.indexOf(e);
                    if (idx >= 0) onRowClick(idx);
                }));
        actions.add(new SheetAction("Seleccionar", null, () -> {
            selected.clear();
            selected.add(entryKey(e));
            refreshHeader();
            adapter.notifyDataSetChanged();
        }));
        actions.add(new SheetAction("Renombrar", null, () -> selectOnly(e, this::askRename)));
        actions.add(new SheetAction("Copiar", null, () -> selectOnly(e, () -> setClipboard(false))));
        actions.add(new SheetAction("Mover", null, () -> selectOnly(e, () -> setClipboard(true))));
        actions.add(new SheetAction("Comprimir en ZIP", null, () -> selectOnly(e, this::askCompress)));
        if (!e.dir) {
            actions.add(new SheetAction("Compartir", null, () -> selectOnly(e, this::shareSelected)));
        }
        actions.add(new SheetAction("Propiedades", null, () -> selectOnly(e, this::showProperties)));
        actions.add(new SheetAction("Borrar", null, () -> selectOnly(e, this::askDelete)));
        showSheet(e.name, actions);
    }

    private void selectOnly(Entry e, Runnable action) {
        selected.clear();
        selected.add(entryKey(e));
        refreshHeader();
        adapter.notifyDataSetChanged();
        action.run();
    }

    // ---------- Miniaturas e iconos reales ----------
    private boolean wantsThumb(Entry e) {
        if (e.dir || e.file == null || e.safId != null) return false;
        String ext = extensionOf(e.name);
        return ext.equals("apk") || isOneOf(ext,
                "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic",
                "mp4", "mkv", "webm", "avi", "mov", "3gp",
                "mp3", "m4a", "flac", "ogg", "opus");
    }

    private String thumbKey(Entry e) {
        return e.file.getAbsolutePath() + "|" + e.modified + "|" + e.size;
    }

    private void loadThumb(Entry e, Holder h, String key) {
        if (thumbFailed.contains(key)) return;
        if (!thumbInFlight.add(key)) return; // ya se está generando
        thumbPool.execute(() -> {
            Bitmap bmp = null;
            try {
                // Caché en disco: reentrar en una carpeta es instantáneo.
                File cacheFile = new File(getCacheDir(),
                        "thumbs/" + Integer.toHexString(key.hashCode()) + "-"
                                + e.size + "-" + e.modified + ".png");
                if (cacheFile.isFile()) {
                    bmp = BitmapFactory.decodeFile(cacheFile.getAbsolutePath());
                }
                if (bmp == null) {
                    bmp = makeThumb(e);
                    if (bmp != null) {
                        cacheFile.getParentFile().mkdirs();
                        try (FileOutputStream out =
                                     new FileOutputStream(cacheFile)) {
                            bmp.compress(Bitmap.CompressFormat.PNG, 90, out);
                        } catch (Exception ignored) {}
                    }
                }
            } catch (Exception | OutOfMemoryError ignored) {}
            if (bmp == null) thumbFailed.add(key);
            thumbInFlight.remove(key);
            if (bmp == null) return;
            final Bitmap done = bmp;
            thumbCache.put(key, done);
            postUi(() -> {
                if (key.equals(h.iconBox.getTag())) {
                    applyThumb(h, done);
                } else {
                    adapter.notifyDataSetChanged();
                }
            });
        });
    }

    private void applyThumb(Holder h, Bitmap bmp) {
        h.icon.setColorFilter(null);
        h.icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) h.icon.getLayoutParams();
        lp.width = dp(52); lp.height = dp(52);
        h.icon.setLayoutParams(lp);
        h.icon.setImageBitmap(bmp);
        h.boundIconRes = -1;
    }

    private Bitmap makeThumb(Entry e) throws IOException {
        String path = e.file.getAbsolutePath();
        String ext = extensionOf(e.name);
        int target = dp(104);
        if (ext.equals("apk")) {
            PackageInfo pi = getPackageManager().getPackageArchiveInfo(path, 0);
            if (pi == null) return null;
            ApplicationInfo ai = pi.applicationInfo;
            ai.sourceDir = path;
            ai.publicSourceDir = path;
            Drawable d = ai.loadIcon(getPackageManager());
            if (d == null) return null;
            Bitmap bmp = Bitmap.createBitmap(target, target, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            d.setBounds(0, 0, target, target);
            d.draw(canvas);
            return bmp;
        }
        // El sistema ya respeta la rotación EXIF y reduce al decodificar.
        Size size = new Size(target, target);
        if (isOneOf(ext, "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic")) {
            return ThumbnailUtils.createImageThumbnail(e.file, size, null);
        }
        if (isOneOf(ext, "mp3", "m4a", "flac", "ogg", "opus")) {
            return ThumbnailUtils.createAudioThumbnail(e.file, size, null);
        }
        return ThumbnailUtils.createVideoThumbnail(e.file, size, null);
    }

    private void showMoreMenu(View anchor) {
        PopupMenu popup = new PopupMenu(this, anchor);
        Menu menu = popup.getMenu();
        if (!selected.isEmpty() && !zipMode && rootMode) {
            if (privKind == PRIV_SHIZUKU && selected.size() == 1) {
                menu.add(0, 35, 0, "Renombrar");
            }
            menu.add(0, 31, 0, "Copiar a Descargas");
            menu.add(0, 32, 1, "Comprimir en ZIP");
            menu.add(0, 33, 2, "Propiedades");
            menu.add(0, 34, 3, "Seleccionar todo");
        } else if (!selected.isEmpty() && !zipMode) {
            if (selected.size() == 1) {
                menu.add(0, 11, 0, "Renombrar");
                menu.add(0, 12, 1, "Propiedades");
            }
            menu.add(0, 13, 2, "Compartir");
            menu.add(0, 14, 3, "Seleccionar todo");
        } else if (zipMode) {
            menu.add(0, 21, 0, "Extraer todo…");
            menu.add(0, 22, 1, "Abrir con otra app");
            menu.add(0, 23, 2, "Propiedades del ZIP");
        } else if (rootMode) {
            menu.add(0, 41, 0, privKind == PRIV_ROOT
                    ? "Salir del modo root" : "Salir a Interno");
            menu.add(0, 42, 1, "Ordenar…");
            menu.add(0, 43, 2, showHidden ? "Ocultar ocultos" : "Mostrar ocultos");
            menu.add(0, 44, 3, "Actualizar");
            menu.add(0, 45, 4, "Propiedades de la carpeta");
        } else {
            menu.add(0, 1, 0, "Nueva carpeta");
            menu.add(0, 2, 1, "Nuevo archivo");
            menu.add(0, 3, 2, "Ordenar…");
            menu.add(0, 4, 3, showHidden ? "Ocultar ocultos" : "Mostrar ocultos");
            menu.add(0, 5, 4, "Actualizar");
            menu.add(0, 7, 5, "Android/data");
            menu.add(0, 8, 6, "Android/obb");
            menu.add(0, 6, 7, "Carpeta raíz (root)");
            menu.add(0, 9, 8, "Acerca de");
        }
        popup.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1: askNewFolder(); return true;
                case 2: askNewFile(); return true;
                case 3: askSort(); return true;
                case 4:
                case 43:
                    showHidden = !showHidden;
                    prefs.edit().putBoolean("showHidden", showHidden).apply();
                    refreshCurrent();
                    return true;
                case 5:
                case 44: refreshCurrent(); return true;
                case 6: askEnterRoot(); return true;
                case 7: openAndroidSpecial("data"); return true;
                case 8: openAndroidSpecial("obb"); return true;
                case 9: showAbout(); return true;
                case 35: askPrivRename(); return true;
                case 31: copyRootSelectedToDownloads(); return true;
                case 32: askCompress(); return true;
                case 33: showProperties(); return true;
                case 34: selectAllShown(); return true;
                case 41: exitRoot(); return true;
                case 42: askSort(); return true;
                case 45: showRootFolderProperties(); return true;
                case 11: askRename(); return true;
                case 12: showProperties(); return true;
                case 13: shareSelected(); return true;
                case 14: selectAllShown(); return true;
                case 21: showExtractOptions(); return true;
                case 22: openFile(zipFile); return true;
                case 23: showZipProperties(); return true;
                default: return false;
            }
        });
        popup.show();
    }

    private void askSort() {
        String[] options = {"Nombre", "Tamaño (mayor primero)", "Fecha (reciente primero)", "Tipo"};
        new AlertDialog.Builder(this)
                .setTitle("Ordenar por")
                .setSingleChoiceItems(options, sortMode, (d, which) -> {
                    sortMode = which;
                    prefs.edit().putInt("sortMode", sortMode).apply();
                    d.dismiss();
                    final List<Entry> snapshot = new ArrayList<>(allEntries);
                    final int sort = sortMode;
                    final String activeFilter = filter;
                    final int gen = ++filterGen;
                    new Thread(() -> {
                        sortEntries(snapshot, sort);
                        List<Entry> shown = filterEntries(snapshot, activeFilter);
                        postUi(() -> {
                            if (gen != filterGen || zipMode) return;
                            allEntries = snapshot;
                            shownEntries = shown;
                            adapter.notifyDataSetChanged();
                        });
                    }).start();
                })
                .show();
    }

    private static class SheetAction {
        final String label;
        final String sub;
        final Runnable action;
        SheetAction(String label, String sub, Runnable action) {
            this.label = label;
            this.sub = sub;
            this.action = action;
        }
    }

    private void showSheet(String title, List<SheetAction> actions) {
        sheetTitle.setText(title);
        sheetRows.removeAllViews();
        for (SheetAction a : actions) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(16), dp(10), dp(16), dp(10));
            row.setMinimumHeight(dp(56));
            row.addView(makeText(a.label, 16, TEXT, false));
            if (a.sub != null) row.addView(makeText(a.sub, 13, MUTED, false));
            row.setOnClickListener(v -> {
                hideSheet();
                a.action.run();
            });
            sheetRows.addView(row);
        }
        sheetScrim.setVisibility(View.VISIBLE);
        sheetScrim.setAlpha(0f);
        sheetScrim.animate().alpha(1f).setDuration(180).start();
        bottomSheet.setVisibility(View.VISIBLE);
        bottomSheet.post(() -> {
            bottomSheet.setTranslationY(bottomSheet.getHeight());
            bottomSheet.animate().translationY(0f).setDuration(220).start();
        });
    }

    private void hideSheet() {
        sheetScrim.animate().alpha(0f).setDuration(160)
                .withEndAction(() -> sheetScrim.setVisibility(View.GONE)).start();
        bottomSheet.animate().translationY(bottomSheet.getHeight()).setDuration(180)
                .withEndAction(() -> bottomSheet.setVisibility(View.GONE)).start();
    }

    private void showFabSheet() {
        if (zipMode) return;
        if (rootMode && privKind != PRIV_SHIZUKU) return;
        List<SheetAction> actions = new ArrayList<>();
        if (rootMode) {
            actions.add(new SheetAction("Nueva carpeta", null, this::askPrivNewFolder));
        } else {
            actions.add(new SheetAction("Nueva carpeta", null, this::askNewFolder));
            actions.add(new SheetAction("Nuevo archivo", null, this::askNewFile));
        }
        if (clipboard != null && !clipboard.isEmpty()) {
            actions.add(new SheetAction("Pegar aquí",
                    (clipboardCut ? "Mover " : "Copiar ") + clipboard.size()
                            + (clipboard.size() == 1 ? " elemento" : " elementos"),
                    rootMode ? this::askPrivPaste : this::askPaste));
        }
        showSheet("Crear", actions);
    }

    // ---------- Operaciones de escritura con Shizuku (Android/data y obb) ----------
    private boolean privWritablePath(String path) {
        return privKind == PRIV_SHIZUKU && rootShell != null && rootShell.isAlive()
                && (path.equals(privBasePath)
                || path.startsWith(privBasePath + "/"));
    }

    private void cancelPriv(AtomicBoolean cancel) {
        cancel.set(true);
        PrivShell shell = rootShell;
        if (shell != null) shell.cancel();
    }

    /** Ejecuta los comandos en orden; para en el primero que falle. */
    private void runPrivShell(String title, List<String> commands, String okMsg) {
        final PrivShell shell = rootShell;
        if (shell == null) return;
        AtomicBoolean cancel = new AtomicBoolean(false);
        OpDialog progress = new OpDialog(title, false, () -> cancelPriv(cancel));
        progress.show();
        new Thread(() -> {
            boolean ok = true;
            try {
                for (String command : commands) {
                    ok = shell.execLong(command, cancel).code == 0;
                    if (!ok) break;
                }
            } catch (Exception e) {
                ok = false;
            }
            final boolean done = ok;
            progress.finish(() -> {
                clearSelection();
                if (rootMode) loadRootCurrent();
                toast(done ? okMsg : cancel.get() ? "Cancelado"
                        : "La operación no se pudo completar");
            });
        }).start();
    }

    private void askPrivDelete() {
        List<Entry> entries = selectedEntries();
        if (entries.isEmpty()) return;
        for (Entry e : entries) {
            if (e.special || !privWritablePath(e.file.getAbsolutePath())) {
                toast("Hay elementos que no se pueden borrar");
                return;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle("Borrar")
                .setMessage("Se borrarán " + entries.size()
                        + (entries.size() == 1 ? " elemento" : " elementos")
                        + " de forma permanente.")
                .setPositiveButton("Borrar", (d, w) -> {
                    List<String> commands = new ArrayList<>();
                    for (Entry e : entries) {
                        commands.add("rm -rf -- "
                                + RootShell.quote(e.file.getAbsolutePath()));
                    }
                    runPrivShell("Borrando…", commands, "Borrado completado");
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void askPrivRename() {
        List<Entry> entries = selectedEntries();
        if (entries.size() != 1) return;
        Entry e = entries.get(0);
        if (e.special || !privWritablePath(e.file.getAbsolutePath())) return;
        EditText input = dialogInput(e.name);
        new AlertDialog.Builder(this)
                .setTitle("Renombrar")
                .setView(input)
                .setPositiveButton("Renombrar", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (!validName(name)) {
                        toast("Nombre no válido");
                        return;
                    }
                    if (name.equals(e.name)) return;
                    String from = RootShell.quote(e.file.getAbsolutePath());
                    String dest = RootShell.quote(rootPath + "/" + name);
                    String tmp = RootShell.quote(rootPath + "/" + privTempName());
                    // Si solo cambian mayúsculas, el destino «existe» porque es
                    // el mismo archivo: se pasa por un nombre intermedio.
                    String command = name.equalsIgnoreCase(e.name)
                            ? "mv -- " + from + " " + tmp + " && if [ ! -e " + dest
                                    + " ] && mv -- " + tmp + " " + dest
                                    + "; then true; else mv -- " + tmp + " " + from
                                    + "; false; fi"
                            : "test ! -e " + dest + " && mv -- " + from + " " + dest;
                    runPrivShell("Renombrando…", Collections.singletonList(command),
                            "Renombrado completado");
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void askPrivNewFolder() {
        if (!privWritablePath(rootPath)) return;
        EditText input = dialogInput("");
        input.setHint("Nombre de la carpeta");
        new AlertDialog.Builder(this)
                .setTitle("Nueva carpeta")
                .setView(input)
                .setPositiveButton("Crear", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (!validName(name)) {
                        toast("Nombre no válido");
                        return;
                    }
                    runPrivShell("Creando carpeta…",
                            Collections.singletonList("mkdir -- "
                                    + RootShell.quote(rootPath + "/" + name)),
                            "Carpeta creada");
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private String privTempName() {
        return ".logitfiles-tmp-" + System.nanoTime();
    }

    private void askPrivPaste() {
        if (clipboard == null || clipboard.isEmpty()
                || !privWritablePath(rootPath)) return;
        final List<File> sources = new ArrayList<>(clipboard);
        final boolean cut = clipboardCut;
        final String destDir = rootPath;
        final PrivShell shell = rootShell;
        new Thread(() -> {
            boolean conflict = false;
            try {
                for (File src : sources) {
                    if (privTest(shell, "-e", destDir + "/" + src.getName())) {
                        conflict = true;
                        break;
                    }
                }
            } catch (Exception e) {
                postUi(() -> toast("No se pudo consultar la carpeta"));
                return;
            }
            final boolean conflictF = conflict;
            postUi(() -> {
                if (!conflictF) {
                    runPrivPaste(shell, sources, destDir, FileOps.SKIP, cut);
                    return;
                }
                showConflictSheet(policy ->
                        runPrivPaste(shell, sources, destDir, policy, cut));
            });
        }).start();
    }

    private void showConflictSheet(IntConsumer run) {
        List<SheetAction> actions = new ArrayList<>();
        actions.add(new SheetAction("Saltar los que ya existan", null,
                () -> run.accept(FileOps.SKIP)));
        actions.add(new SheetAction("Renombrar los nuevos", null,
                () -> run.accept(FileOps.RENAME)));
        actions.add(new SheetAction("Sobrescribir",
                "Las carpetas se fusionan; no se borra lo que ya hay en ellas",
                () -> run.accept(FileOps.OVERWRITE)));
        showSheet("Ya existen elementos con ese nombre", actions);
    }

    private void runPrivPaste(PrivShell shell, List<File> sources, String destDir,
                              int policy, boolean cut) {
        AtomicBoolean cancel = new AtomicBoolean(false);
        OpDialog progress = new OpDialog(cut ? "Moviendo…" : "Copiando…", false,
                () -> cancelPriv(cancel));
        progress.show();
        new Thread(() -> {
            int[] counts = new int[3];
            for (File src : sources) {
                if (cancel.get()) break;
                progress.update(0, 0, src.getName());
                FileOps.Outcome outcome;
                try {
                    outcome = privPasteOne(shell, src, destDir, policy, cut, cancel);
                } catch (Exception e) {
                    outcome = FileOps.Outcome.FAILED;
                }
                counts[outcome.ordinal()]++;
            }
            progress.finish(() -> {
                if (cut && counts[2] == 0 && !cancel.get()) clipboard = null;
                clearSelection();
                if (rootMode) loadRootCurrent();
                toast(pasteSummary(counts, cut, cancel.get()));
            });
        }).start();
    }

    private String pasteSummary(int[] counts, boolean cut, boolean cancelled) {
        String msg = counts[0] + (cut ? " movidos" : " copiados");
        if (counts[1] > 0) msg += " · " + counts[1] + " saltados";
        if (counts[2] > 0) msg += " · " + counts[2] + " con error";
        if (cancelled) msg += " · cancelado";
        return msg;
    }

    private boolean privTest(PrivShell shell, String flag, String path) throws Exception {
        int code = shell.exec("[ " + flag + " " + RootShell.quote(path) + " ]", 15000).code;
        // Un fallo no es un «no existe»: de eso depende qué se borra al deshacer.
        if (code != 0 && code != 1) throw new IOException("Comprobación fallida");
        return code == 0;
    }

    /** Mismas reglas que FileOps.paste, pero con la shell privilegiada. */
    private FileOps.Outcome privPasteOne(PrivShell shell, File src, String destDir,
                                         int policy, boolean cut, AtomicBoolean cancel)
            throws Exception {
        String from = src.getAbsolutePath();
        String to = destDir + "/" + src.getName();
        if (from.equals(to)) return FileOps.Outcome.SKIPPED;
        // Ni dentro de sí misma ni sobre una carpeta que la contiene.
        if (to.startsWith(from + "/") || from.startsWith(to + "/")) {
            return FileOps.Outcome.FAILED;
        }
        boolean exists = privTest(shell, "-e", to);
        if (exists && policy == FileOps.SKIP) return FileOps.Outcome.SKIPPED;
        if (exists && policy == FileOps.RENAME) {
            boolean dir = privTest(shell, "-d", from);
            String stem = dir ? src.getName() : FileOps.stripExtension(src.getName());
            String ext = src.getName().substring(stem.length());
            for (int i = 2; exists; i++) {
                to = destDir + "/" + stem + " (" + i + ")" + ext;
                exists = privTest(shell, "-e", to);
            }
        }
        String qFrom = RootShell.quote(from);
        String qTo = RootShell.quote(to);
        String copy;
        String undo;
        if (!exists) {
            copy = "cp -r -- " + qFrom + " " + qTo;
            undo = "rm -rf -- " + qTo; // no existía: es solo la copia a medias
        } else {
            boolean dir = privTest(shell, "-d", from);
            if (dir != privTest(shell, "-d", to)) return FileOps.Outcome.FAILED;
            if (dir) {
                copy = "cp -r -- " + qFrom + " " + RootShell.quote(destDir + "/");
                undo = null; // fusionada con lo que había: no se toca
            } else {
                String tmp = RootShell.quote(destDir + "/" + privTempName());
                copy = "cp -- " + qFrom + " " + tmp + " && mv -f -- " + tmp + " " + qTo;
                undo = "rm -f -- " + tmp;
            }
        }
        boolean ok = false;
        try {
            ok = shell.execLong(copy, cancel).code == 0;
        } finally {
            if (!ok && undo != null && shell.isAlive()) shell.exec(undo, 60000);
        }
        if (!ok) return FileOps.Outcome.FAILED;
        // El origen se borra solo con la copia terminada.
        if (cut && shell.exec("rm -rf -- " + qFrom, 10 * 60 * 1000L).code != 0) {
            return FileOps.Outcome.FAILED;
        }
        return FileOps.Outcome.DONE;
    }

    // ---------- Abrir desde otras apps / selector de archivos ----------
    private void handleExternalIntent(Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        if (Intent.ACTION_GET_CONTENT.equals(intent.getAction())) {
            pickerMode = true;
            pickerType = intent.getType();
            toast("Toca un archivo para seleccionarlo");
            return;
        }
        if (!Intent.ACTION_VIEW.equals(intent.getAction())) return;
        Uri uri = intent.getData();
        if (uri == null) return;
        if (zipMode) exitZip();
        if (rootMode) exitRoot(false);
        // Nombre original del documento (el que trae el intent o el
        // proveedor de contenido), no el nombre con números que algunas
        // apps de mensajería ponen al guardar el adjunto.
        String name = originalName(uri, intent);
        String type = intent.getType();
        File file = resolveUriToFile(uri);
        if (file != null && file.exists() && !file.isDirectory()
                && name != null && !name.equals(file.getName())
                && isGeneratedChatName(file.getName())
                && !isGeneratedChatName(name)) {
            // Ya guardado con nombre generado: se guarda una copia con
            // el nombre original en Descargas/LogitFiles y se muestra
            // esa, sin tocar el archivo de la otra app.
            if (isZipName(name)) copyIncomingZip(uri, name);
            else copyIncomingFile(uri, name, type);
            return;
        }
        if (file != null && file.exists()) {
            showExternalFile(file, uri, type);
            return;
        }
        // Sin ruta real (p. ej. un adjunto): un ZIP se copia a la caché
        // y se abre en el visor; el resto se guarda en
        // Descargas/LogitFiles con su nombre original.
        boolean zip = (name != null && isZipName(name))
                || "application/zip".equals(type)
                || "application/x-zip-compressed".equals(type);
        if (zip) {
            copyIncomingZip(uri, name);
        } else {
            copyIncomingFile(uri, name, type);
        }
    }

    private void showExternalFile(File file, Uri uri, String type) {
        if (file.isDirectory()) {
            if (isUnderStorage(file)) navigate(file);
            else toast("Esa carpeta está fuera del almacenamiento accesible.");
            return;
        }
        File parent = file.getParentFile();
        boolean parentOk = parent != null && isUnderStorage(parent);
        if (isZipName(file.getName())) {
            if (parentOk) navigate(parent);
            openZip(file);
        } else if (parentOk) {
            navigate(parent);
            selected.add(file.getAbsolutePath());
            refreshHeader();
            final File dir = parent;
            final String path = file.getAbsolutePath();
            main.postDelayed(() -> {
                if (!dir.equals(current) || zipMode || rootMode) return;
                for (int i = 0; i < shownEntries.size(); i++) {
                    if (shownEntries.get(i).file.getAbsolutePath().equals(path)) {
                        listView.setSelection(i);
                        break;
                    }
                }
            }, 700);
        } else {
            showExternalDialog(file.getName(), uri, type);
        }
    }

    private void showExternalDialog(String name, Uri uri, String type) {
        new AlertDialog.Builder(this)
                .setTitle(name != null && !name.isEmpty() ? name : "Archivo")
                .setMessage("Este archivo no está en el almacenamiento "
                        + "accesible, así que no se puede mostrar su carpeta.")
                .setPositiveButton("Abrir con", (d, w) -> {
                    Intent view = new Intent(Intent.ACTION_VIEW);
                    view.setDataAndType(uri, type != null ? type : "*/*");
                    view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    Intent chooser = chooserWithoutSelf(view, "Abrir con");
                    try {
                        startActivity(chooser);
                    } catch (ActivityNotFoundException e) {
                        toast("No hay ninguna app para abrir este archivo");
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private File resolveUriToFile(Uri uri) {
        try {
            if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
                return new File(uri.getPath());
            }
            if (!"content".equals(uri.getScheme())) return null;
            if (DocumentsContract.isDocumentUri(this, uri)) {
                String authority = uri.getAuthority();
                String docId = DocumentsContract.getDocumentId(uri);
                if ("com.android.externalstorage.documents".equals(authority)
                        && docId != null) {
                    int colon = docId.indexOf(':');
                    if (colon >= 0) {
                        String volume = docId.substring(0, colon);
                        String rest = docId.substring(colon + 1);
                        if ("primary".equalsIgnoreCase(volume)) {
                            return new File(root, rest);
                        }
                        return new File("/storage/" + volume, rest);
                    }
                }
                if ("com.android.providers.downloads.documents".equals(authority)
                        && docId != null && docId.startsWith("raw:")) {
                    return new File(docId.substring(4));
                }
            }
            try (Cursor cursor = getContentResolver().query(uri,
                    new String[]{"_data"}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int idx = cursor.getColumnIndex("_data");
                    if (idx >= 0) {
                        String path = cursor.getString(idx);
                        if (path != null && !path.isEmpty()) return new File(path);
                    }
                }
            }
            String path = uri.getPath();
            if (path != null && path.startsWith("/storage/")) return new File(path);
        } catch (Exception ignored) {
            // Sin ruta real: se trata como adjunto sin carpeta.
        }
        return null;
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String name = cursor.getString(idx);
                    if (name != null && !name.isEmpty()) return name;
                }
            }
        } catch (Exception ignored) {
        }
        String segment = uri.getLastPathSegment();
        return segment != null ? Uri.decode(segment) : null;
    }

    // Nombre original del documento: primero el que trae el intent
    // (título o etiqueta), luego DISPLAY_NAME del proveedor. Si algún
    // candidato es un nombre generado con números y otro no, gana el
    // que no lo es. Sin candidato útil, se deja el que haya.
    private String originalName(Uri uri, Intent intent) {
        String[] candidates = new String[4];
        if (intent != null) {
            candidates[0] = intent.getStringExtra(Intent.EXTRA_TITLE);
            if (intent.getClipData() != null
                    && intent.getClipData().getDescription() != null
                    && intent.getClipData().getDescription().getLabel() != null) {
                candidates[1] = intent.getClipData().getDescription()
                        .getLabel().toString();
            }
        }
        candidates[2] = queryDisplayName(uri);
        String segment = uri.getLastPathSegment();
        candidates[3] = segment != null ? Uri.decode(segment) : null;
        String fallback = null;
        for (String candidate : candidates) {
            String clean = sanitizeFileName(candidate);
            if (clean == null) continue;
            if (fallback == null) fallback = clean;
            if (!isGeneratedChatName(clean)) return clean;
        }
        return fallback;
    }

    // Nombres que las apps de mensajería generan al guardar adjuntos,
    // p. ej. DOC-20261224-WA0001.pdf o «WhatsApp Document ...».
    private boolean isGeneratedChatName(String name) {
        if (name == null) return false;
        String n = name.trim();
        return n.matches("(?i)(DOC|IMG|VID|AUD|PTT|STK|GIF)-\\d{8}-WA\\d+.*")
                || n.matches("(?i)WhatsApp\\s+(Image|Video|Audio|Document|"
                        + "Imagen|Vídeo|Video|Documento)\\b.*\\d.*")
                || n.matches("(?i)WhatsApp\\s+\\d{4}.*");
    }

    // Nombre seguro para guardar: sin rutas ni caracteres de control,
    // con la extensión conservada aunque el nombre sea muy largo.
    private String sanitizeFileName(String name) {
        if (name == null) return null;
        // Algunos orígenes traen la ruta entera como nombre.
        String clean = name.trim();
        int slash = Math.max(clean.lastIndexOf('/'), clean.lastIndexOf('\\'));
        if (slash >= 0) clean = clean.substring(slash + 1);
        clean = clean.replace('/', '_').replace('\\', '_')
                .replaceAll("[\\u0000-\\u001f\\u007f]", "").trim();
        if (clean.isEmpty() || clean.equals(".") || clean.equals("..")) {
            return null;
        }
        if (clean.length() > 120) {
            int dot = clean.lastIndexOf('.');
            String ext = dot > 0 && clean.length() - dot <= 16
                    ? clean.substring(dot) : "";
            clean = clean.substring(0, 120 - ext.length()).trim() + ext;
        }
        return clean;
    }

    private void copyIncomingZip(Uri uri, String name) {
        String clean = sanitizeFileName(name);
        final String safe = clean == null ? "archivo.zip" : clean;
        toast("Abriendo ZIP…");
        new Thread(() -> {
            File dest = null;
            try {
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    dest = FileOps.saveIncoming(in, new File(getCacheDir(), "incoming"), safe);
                }
                dest.setLastModified(System.currentTimeMillis()); // en uso: que no se limpie
            } catch (Exception e) {
                dest = null;
            }
            final File result = dest;
            postUi(() -> {
                if (result != null && result.isFile()) openZip(result);
                else toast("No se pudo abrir el ZIP");
            });
        }).start();
    }

    // Adjunto sin ruta real (o ya guardado por otra app con nombre
    // generado): se guarda en Descargas/LogitFiles con el nombre
    // original del documento, sin sobrescribir, y se muestra
    // seleccionado en su carpeta. Nunca se ejecuta.
    private void copyIncomingFile(Uri uri, String name, String type) {
        String clean = sanitizeFileName(name);
        final String safe = clean == null ? "archivo" : clean;
        toast("Abriendo archivo…");
        new Thread(() -> {
            File dest = null;
            try {
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    dest = FileOps.saveIncoming(in, new File(root, "Download/LogitFiles"), safe);
                }
            } catch (Exception e) {
                dest = null;
            }
            final File result = dest;
            postUi(() -> {
                if (result != null && result.isFile()) {
                    showExternalFile(result, uri, type);
                } else {
                    showExternalDialog(name, uri, type);
                }
            });
        }).start();
    }

    private void pickerReturn(File file) {
        String mime = ShareProvider.mimeOf(file);
        if (pickerType != null && !pickerType.equals("*/*")
                && !pickerType.equals(mime)
                && !(pickerType.endsWith("/*") && mime.startsWith(
                        pickerType.substring(0, pickerType.length() - 1)))) {
            toast("Ese archivo no es del tipo solicitado.");
            return;
        }
        Intent result = new Intent();
        result.setDataAndType(ShareProvider.uriFor(file), mime);
        result.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        setResult(RESULT_OK, result);
        finish();
    }

    // ---------- Abrir / compartir ----------
    private boolean isZipName(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".zip");
    }

    /** Quita LogitFiles del selector: abriría una copia de lo mismo. */
    private Intent chooserWithoutSelf(Intent intent, String title) {
        Intent chooser = Intent.createChooser(intent, title);
        chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                new ComponentName[]{new ComponentName(this, MainActivity.class)});
        return chooser;
    }

    private void openFile(File f) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(ShareProvider.uriFor(f), ShareProvider.mimeOf(f));
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(chooserWithoutSelf(intent, "Abrir con"));
        } catch (ActivityNotFoundException e) {
            toast("No hay ninguna app para abrir este archivo");
        }
    }

    private void shareSelected() {
        if (rootMode) return;
        List<File> files = selectedFiles();
        if (files.isEmpty()) return;
        try {
            if (files.size() == 1) {
                File f = files.get(0);
                if (f.isDirectory()) {
                    toast("Las carpetas no se pueden compartir directamente");
                    return;
                }
                Intent intent = new Intent(Intent.ACTION_SEND);
                intent.setType(ShareProvider.mimeOf(f));
                intent.putExtra(Intent.EXTRA_STREAM, ShareProvider.uriFor(f));
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(intent, "Compartir"));
            } else {
                ArrayList<Uri> uris = new ArrayList<>();
                for (File f : files) {
                    if (!f.isDirectory()) uris.add(ShareProvider.uriFor(f));
                }
                if (uris.isEmpty()) {
                    toast("Las carpetas no se pueden compartir directamente");
                    return;
                }
                Intent intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
                intent.setType("*/*");
                intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(intent, "Compartir"));
            }
        } catch (ActivityNotFoundException e) {
            toast("No hay ninguna app para compartir");
        } catch (RuntimeException e) {
            // Android limita el tamaño del envío a otra app.
            toast("Son demasiados archivos para compartirlos a la vez");
        }
    }

    // ---------- Diálogos básicos ----------
    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    private void showMessage(String title, String msg) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setPositiveButton("Vale", null)
                .show();
    }

    private EditText dialogInput(String initial) {
        EditText input = new EditText(this);
        input.setText(initial);
        input.setSingleLine(true);
        input.setTextColor(TEXT);
        input.setPadding(dp(16), dp(12), dp(16), dp(12));
        if (initial != null) input.setSelection(initial.length());
        return input;
    }

    private boolean validName(String name) {
        return !name.isEmpty() && !name.contains("/") && !name.equals(".") && !name.equals("..");
    }

    private void askNewFolder() {
        if (rootMode) return;
        EditText input = dialogInput("");
        input.setHint("Nombre de la carpeta");
        new AlertDialog.Builder(this)
                .setTitle("Nueva carpeta")
                .setView(input)
                .setPositiveButton("Crear", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (!validName(name)) {
                        toast("Nombre no válido");
                        return;
                    }
                    File dir = new File(current, name);
                    if (dir.exists()) toast("Ya existe algo con ese nombre");
                    else if (dir.mkdir()) loadCurrent();
                    else toast("No se pudo crear la carpeta");
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void askNewFile() {
        if (rootMode) return;
        EditText input = dialogInput("nuevo.txt");
        input.setHint("Nombre del archivo");
        input.setSelection(0, 5);
        new AlertDialog.Builder(this)
                .setTitle("Nuevo archivo")
                .setView(input)
                .setPositiveButton("Crear", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (!validName(name)) {
                        toast("Nombre no válido");
                        return;
                    }
                    File file = new File(current, name);
                    if (file.exists()) {
                        toast("Ya existe algo con ese nombre");
                        return;
                    }
                    try {
                        if (file.createNewFile()) {
                            loadCurrent();
                            toast("Archivo creado: " + name);
                        } else {
                            toast("No se pudo crear el archivo");
                        }
                    } catch (IOException e) {
                        toast("No se pudo crear el archivo");
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void askRename() {
        if (rootMode) return;
        List<File> files = selectedFiles();
        if (files.size() != 1) return;
        File file = files.get(0);
        EditText input = dialogInput(file.getName());
        new AlertDialog.Builder(this)
                .setTitle("Renombrar")
                .setView(input)
                .setPositiveButton("Renombrar", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (!validName(name)) {
                        toast("Nombre no válido");
                        return;
                    }
                    File dest = new File(file.getParentFile(), name);
                    if (dest.exists() && !dest.equals(file)
                            && !FileOps.onlyCaseChanges(file, dest)) {
                        toast("Ya existe algo con ese nombre");
                    } else if (FileOps.rename(file, dest)) {
                        clearSelection();
                        loadCurrent();
                    } else {
                        toast("No se pudo renombrar");
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void showProperties() {
        if (rootMode) {
            showRootProperties(selectedEntries());
            return;
        }
        List<File> files = selectedFiles();
        if (files.size() != 1) return;
        File f = files.get(0);
        TextView text = makeText("", 15, TEXT, false);
        text.setPadding(dp(20), dp(14), dp(20), dp(6));
        String date = new SimpleDateFormat("dd/MM/yyyy HH:mm", new Locale("es", "ES"))
                .format(new Date(f.lastModified()));
        String base = "Nombre: " + f.getName()
                + "\nRuta: " + f.getAbsolutePath()
                + "\nTipo: " + (f.isDirectory() ? "Carpeta" : typeName(f.getName()))
                + "\nModificado: " + date;
        String extra = "";
        if (!f.isDirectory() && extensionOf(f.getName()).equals("apk")) {
            try {
                PackageInfo pi = getPackageManager()
                        .getPackageArchiveInfo(f.getAbsolutePath(), 0);
                if (pi != null) {
                    ApplicationInfo ai = pi.applicationInfo;
                    ai.sourceDir = f.getAbsolutePath();
                    ai.publicSourceDir = f.getAbsolutePath();
                    extra = "\nApp: " + ai.loadLabel(getPackageManager())
                            + "\nPaquete: " + pi.packageName
                            + "\nVersión: " + pi.versionName
                            + " (" + pi.getLongVersionCode() + ")";
                }
            } catch (Exception ignored) {}
        }
        text.setText(base + extra + (f.isDirectory()
                ? "\nTamaño: calculando…" : "\nTamaño: " + humanSize(f.length())));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Propiedades")
                .setView(text)
                .setPositiveButton("Vale", null)
                .create();
        dialog.show();
        if (f.isDirectory()) {
            new Thread(() -> {
                long[] stats = folderStats(f);
                postUi(() -> {
                    if (dialog.isShowing()) {
                        text.setText(base + "\nTamaño: " + humanSize(stats[0])
                                + "\nContenido: " + stats[1] + " archivos, "
                                + stats[2] + " carpetas");
                    }
                });
            }).start();
        }
    }

    // ---------- Modo root (solo lectura) ----------
    private void askEnterRoot() {
        if (rootMode) return;
        new AlertDialog.Builder(this)
                .setTitle("Carpeta raíz (root)")
                .setMessage("El acceso a la raíz del sistema requiere un "
                        + "dispositivo con root. Al continuar se solicitará "
                        + "permiso de superusuario para LogitFiles.\n\n"
                        + "El modo root es de solo lectura: permite ver y copiar "
                        + "archivos fuera de las carpetas del sistema.")
                .setPositiveButton("Continuar", (d, w) -> enterRoot())
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void enterRoot() {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        RootShell shell = new RootShell();
        OpDialog progress = new OpDialog("Pidiendo permiso root…", false, () -> {
            cancelled.set(true);
            shell.close();
        });
        progress.keepAlive = false;
        progress.show();
        new Thread(() -> {
            boolean ok = false;
            try {
                shell.start();
                RootShell.Result id = shell.exec("id", 60000);
                for (String line : id.lines) {
                    if (line.contains("uid=0")) ok = true;
                }
                if (id.code != 0) ok = false;
            } catch (Exception e) {
                ok = false;
            }
            final boolean granted = ok;
            main.post(() -> {
                progress.dismiss();
                if (cancelled.get() || isDestroyed()) {
                    shell.close();
                    return;
                }
                if (!granted) {
                    shell.close();
                    showMessage("Sin acceso root",
                            "No se obtuvo permiso de superusuario. Sin root, "
                                    + "Android no permite ver carpetas del "
                                    + "sistema como /data/data.");
                    return;
                }
                rootShell = shell;
                rootMode = true;
                privKind = PRIV_ROOT;
                privBasePath = "/";
                privBaseLabel = "Raíz (root)";
                rootPath = "/";
                selected.clear();
                if (searchRow.getVisibility() == View.VISIBLE) showSearch(false);
                filter = "";
                refreshHeader();
                rebuildBreadcrumb();
                loadRootCurrent();
                toast("Modo root · Solo lectura");
            });
        }).start();
    }

    private void exitRoot() {
        exitRoot(true);
    }

    private void exitRoot(boolean announce) {
        if (!rootMode) return;
        rootMode = false;
        privKind = PRIV_NONE;
        safTreeUri = null;
        safWhich = null;
        safStack.clear();
        if (rootShell != null) {
            rootShell.close();
            rootShell = null;
        }
        selected.clear();
        if (searchRow.getVisibility() == View.VISIBLE) showSearch(false);
        filter = "";
        refreshHeader();
        updateTabs(false);
        rebuildBreadcrumb();
        loadCurrent();
        if (announce) toast("Explorador normal");
    }

    private void handleRootSessionLost(String detail) {
        boolean wasShizuku = privKind == PRIV_SHIZUKU;
        exitRoot(false);
        showMessage(wasShizuku ? "Se perdió el acceso Shizuku"
                        : "Se perdió el acceso root",
                detail);
    }

    private String privDisplayPath() {
        if (privKind == PRIV_SAF) {
            StringBuilder sb = new StringBuilder(
                    "sd".equals(safWhich) ? sdLabel : "Android/" + safWhich);
            for (int i = 1; i < safStack.size(); i++) {
                sb.append("/").append(safStack.get(i).name);
            }
            return sb.toString();
        }
        return rootPath;
    }

    // ---------- Android/data y Android/obb (Shizuku / SAF) ----------
    private String androidSpecialOf(File dir) {
        String path = dir.getAbsolutePath();
        if (path.equals(root.getAbsolutePath() + "/Android/data")) return "data";
        if (path.equals(root.getAbsolutePath() + "/Android/obb")) return "obb";
        return null;
    }

    private void openAndroidSpecial(String which) {
        if (rootMode || zipMode) return;
        // ¿Carpeta SAF ya concedida antes? Se abre directamente.
        Uri persisted = persistedSafUri(which);
        if (persisted != null) {
            enterSaf(which, persisted);
            return;
        }
        // Vía directa: en Android antiguo puede funcionar; en el moderno
        // Android excluye data/obb incluso del permiso de todos los archivos.
        File dir = new File(root, "Android/" + which);
        new Thread(() -> {
            File[] files = null;
            try {
                files = dir.listFiles();
            } catch (SecurityException ignored) {
            }
            boolean direct = files != null && files.length > 0;
            postUi(() -> {
                if (direct) {
                    current = dir;
                    selected.clear();
                    refreshHeader();
                    updateTabs(true);
                    rebuildBreadcrumb();
                    loadCurrent();
                } else {
                    showAndroidSpecialDialog(which);
                }
            });
        }).start();
    }

    private Uri persistedSafUri(String which) {
        String saved = prefs.getString("safUri_" + which, null);
        if (saved == null) return null;
        Uri uri = Uri.parse(saved);
        for (android.content.UriPermission perm : getContentResolver()
                .getPersistedUriPermissions()) {
            if (perm.getUri().equals(uri) && perm.isReadPermission()) return uri;
        }
        return null;
    }

    private void showAndroidSpecialDialog(String which) {
        new AlertDialog.Builder(this)
                .setTitle("Android/" + which)
                .setMessage("Android restringe el acceso a Android/" + which
                        + " incluso con el permiso de acceso a todos los "
                        + "archivos.\n\n"
                        + "· Shizuku: acceso con identidad shell, sin root. "
                        + "Requiere la app Shizuku en marcha.\n"
                        + "· Conceder carpeta: selector del sistema; en "
                        + "versiones recientes de Android puede estar "
                        + "bloqueado para Android/" + which + ".")
                .setPositiveButton("Usar Shizuku", (d, w) -> enterShizuku(which))
                .setNeutralButton("Conceder carpeta", (d, w) -> launchSafGrant(which))
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void enterShizuku(String which) {
        boolean running;
        try {
            running = Shizuku.pingBinder();
        } catch (Throwable t) {
            running = false;
        }
        if (!running) {
            showShizukuUnavailable(which);
            return;
        }
        try {
            if (Shizuku.isPreV11()) {
                showMessage("Shizuku antiguo",
                        "La versión de Shizuku instalada es demasiado antigua. "
                                + "Se requiere una versión reciente o conceder "
                                + "la carpeta con el selector del sistema.");
                return;
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                bindShizuku(which);
                return;
            }
        } catch (Throwable t) {
            showShizukuUnavailable(which);
            return;
        }
        Shizuku.OnRequestPermissionResultListener[] holder =
                new Shizuku.OnRequestPermissionResultListener[1];
        holder[0] = (requestCode, grantResult) -> {
            Shizuku.removeRequestPermissionResultListener(holder[0]);
            if (requestCode != 1001) return;
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                bindShizuku(which);
            } else {
                new AlertDialog.Builder(this)
                        .setTitle("Permiso denegado")
                        .setMessage("LogitFiles no está autorizado en Shizuku. "
                                + "La autorización se gestiona en Shizuku > "
                                + "Aplicaciones autorizadas.")
                        .setPositiveButton("Abrir Shizuku",
                                (d, w) -> openShizukuApp())
                        .setNeutralButton("Conceder carpeta",
                                (d, w) -> launchSafGrant(which))
                        .setNegativeButton("Cancelar", null)
                        .show();
            }
        };
        Shizuku.addRequestPermissionResultListener(holder[0]);
        try {
            Shizuku.requestPermission(1001);
        } catch (Throwable t) {
            Shizuku.removeRequestPermissionResultListener(holder[0]);
            showShizukuUnavailable(which);
        }
    }

    private void openShizukuApp() {
        Intent intent = getPackageManager()
                .getLaunchIntentForPackage("moe.shizuku.privileged.api");
        if (intent != null) {
            startActivity(intent);
        } else {
            toast("Shizuku no está instalado");
        }
    }

    private void showShizukuUnavailable(String which) {
        boolean installed = getPackageManager()
                .getLaunchIntentForPackage("moe.shizuku.privileged.api") != null;
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("Shizuku no está arrancado")
                .setMessage(installed
                        ? "Shizuku está instalado pero no está en marcha. "
                                + "Puede iniciarse desde su app con la "
                                + "depuración inalámbrica."
                        : "Shizuku no está instalado. Shizuku permite el "
                                + "acceso a Android/" + which + " sin root, "
                                + "con identidad shell.")
                .setNeutralButton("Conceder carpeta", (d, w) -> launchSafGrant(which))
                .setNegativeButton("Cancelar", null);
        if (installed) {
            builder.setPositiveButton("Abrir Shizuku", (d, w) -> openShizukuApp());
        }
        builder.show();
    }

    private void bindShizuku(String which) {
        Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(
                new ComponentName(getPackageName(), PrivService.class.getName()))
                .daemon(false)
                .processNameSuffix("priv")
                .tag("LogitFilesPriv")
                .version(5); // subir al cambiar PrivService
        AtomicBoolean done = new AtomicBoolean(false);
        ServiceConnection[] connHolder = new ServiceConnection[1];
        OpDialog progress = new OpDialog("Conectando con Shizuku…", false, () -> {
            done.set(true);
            try {
                Shizuku.unbindUserService(args, connHolder[0], true);
            } catch (Throwable ignored) {
            }
        });
        progress.keepAlive = false;
        progress.closeOnCancel = true;
        progress.show();
        main.postDelayed(() -> {
            if (!done.get()) {
                done.set(true);
                progress.dismiss();
                try {
                    Shizuku.unbindUserService(args, connHolder[0], true);
                } catch (Throwable ignored) {
                }
                showMessage("Shizuku no respondió",
                        "No se pudo conectar con el servicio de Shizuku.");
            }
        }, 20000);
        connHolder[0] = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                if (done.get()) return;
                IPrivService service = IPrivService.Stub.asInterface(binder);
                ShizukuShell shell = new ShizukuShell(service, args, connHolder[0]);
                new Thread(() -> {
                    boolean ok = false;
                    try {
                        RootShell.Result id = shell.exec("id", 15000);
                        for (String line : id.lines) {
                            if (line.contains("uid=2000") || line.contains("uid=0")) {
                                ok = true;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    final boolean granted = ok;
                    main.post(() -> {
                        if (done.get() || isDestroyed()) {
                            shell.close();
                            return;
                        }
                        done.set(true);
                        progress.dismiss();
                        if (!granted) {
                            shell.close();
                            showMessage("Shizuku no dio acceso",
                                    "El servicio de Shizuku respondió sin "
                                            + "identidad shell.");
                            return;
                        }
                        rootShell = shell;
                        rootMode = true;
                        privKind = PRIV_SHIZUKU;
                        privBasePath = root.getAbsolutePath() + "/Android/" + which;
                        privBaseLabel = "Android/" + which;
                        rootPath = privBasePath;
                        selected.clear();
                        if (searchRow.getVisibility() == View.VISIBLE) {
                            showSearch(false);
                        }
                        filter = "";
                        refreshHeader();
                        rebuildBreadcrumb();
                        loadRootCurrent();
                        toast("Android/" + which + " · Shizuku");
                    });
                }).start();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                if (rootMode && privKind == PRIV_SHIZUKU) {
                    handleRootSessionLost("El servicio de Shizuku se desconectó.");
                }
            }
        };
        try {
            Shizuku.bindUserService(args, connHolder[0]);
        } catch (Throwable t) {
            done.set(true);
            progress.dismiss();
            showShizukuUnavailable(which);
        }
    }

    private void launchSafGrant(String which) {
        pendingSafWhich = which;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        String docId = "sd".equals(which)
                ? (sdVolumeId == null ? "" : sdVolumeId + ":")
                : "primary:Android/" + which;
        Uri initial = DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", docId);
        intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial);
        try {
            startActivityForResult(intent, 2001);
        } catch (ActivityNotFoundException e) {
            toast("Selector de carpetas no disponible");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != 2001) return;
        String which = pendingSafWhich == null ? "data" : pendingSafWhich;
        pendingSafWhich = null;
        Uri uri = data == null ? null : data.getData();
        if (resultCode != RESULT_OK || uri == null) {
            AlertDialog.Builder denied = new AlertDialog.Builder(this)
                    .setTitle("Carpeta no concedida")
                    .setMessage("sd".equals(which)
                            ? "No se concedió el acceso a la tarjeta SD."
                            : "No se concedió la carpeta. En versiones "
                                    + "recientes de Android el selector puede "
                                    + "bloquear Android/" + which + ".")
                    .setNegativeButton("Cancelar", null);
            if ("sd".equals(which)) {
                denied.setPositiveButton("Dar permiso",
                        (d, w) -> requestAllFilesAccess());
            } else {
                denied.setPositiveButton("Usar Shizuku",
                        (d, w) -> enterShizuku(which));
            }
            denied.show();
            return;
        }
        String docId = DocumentsContract.getTreeDocumentId(uri);
        boolean valid = "sd".equals(which)
                ? sdVolumeId != null && docId.startsWith(sdVolumeId + ":")
                : docId.endsWith("Android/" + which);
        if (!valid) {
            AlertDialog.Builder invalid = new AlertDialog.Builder(this)
                    .setTitle("Carpeta no válida")
                    .setMessage("sd".equals(which)
                            ? "La carpeta concedida no es la tarjeta SD."
                            : "La carpeta concedida no es Android/" + which + ".")
                    .setPositiveButton("Intentarlo otra vez",
                            (d, w) -> launchSafGrant(which))
                    .setNegativeButton("Cancelar", null);
            if (!"sd".equals(which)) {
                invalid.setNeutralButton("Usar Shizuku",
                        (d, w) -> enterShizuku(which));
            }
            invalid.show();
            return;
        }
        try {
            getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (SecurityException ignored) {
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored2) {
            }
        }
        prefs.edit().putString("safUri_" + which, uri.toString()).apply();
        enterSaf(which, uri);
    }

    private void enterSaf(String which, Uri treeUri) {
        rootMode = true;
        privKind = PRIV_SAF;
        safWhich = which;
        safTreeUri = treeUri;
        privBaseLabel = "sd".equals(which) ? sdLabel : "Android/" + which;
        safStack.clear();
        safStack.add(new SafCrumb(
                DocumentsContract.getTreeDocumentId(treeUri), privBaseLabel));
        selected.clear();
        if (searchRow.getVisibility() == View.VISIBLE) showSearch(false);
        filter = "";
        refreshHeader();
        rebuildBreadcrumb();
        loadRootCurrent();
    }

    private void navigateSafTo(int index) {
        if (privKind != PRIV_SAF || index < 0 || index >= safStack.size()) return;
        while (safStack.size() > index + 1) safStack.remove(safStack.size() - 1);
        selected.clear();
        if (searchRow.getVisibility() == View.VISIBLE) showSearch(false);
        filter = "";
        refreshHeader();
        rebuildBreadcrumb();
        loadRootCurrent();
    }

    private void loadSafCurrent() {
        final Uri tree = safTreeUri;
        final SafCrumb crumb = safStack.get(safStack.size() - 1);
        final boolean hidden = showHidden;
        final int sort = sortMode;
        final String activeFilter = filter;
        final int gen = ++loadGen;
        filterGen++;
        loadingBar.setVisibility(View.VISIBLE);
        new Thread(() -> {
            List<Entry> entries = new ArrayList<>();
            boolean readable = true;
            try {
                entries = safChildren(tree, crumb.docId, hidden);
                sortEntries(entries, sort);
            } catch (Exception e) {
                readable = false;
            }
            List<Entry> shown = filterEntries(entries, activeFilter);
            final boolean readableF = readable;
            final List<Entry> entriesF = entries;
            postUi(() -> {
                if (gen != loadGen || !rootMode || privKind != PRIV_SAF || zipMode) {
                    return;
                }
                loadingBar.setVisibility(View.GONE);
                if (!readableF && safStack.size() == 1) {
                    String which = safWhich;
                    exitRoot(false);
                    if ("sd".equals(which)) showSdGrantDialog();
                    else showAndroidSpecialDialog(which);
                    return;
                }
                currentReadable = readableF;
                showLoaded(entriesF, shown, activeFilter);
            });
        }).start();
    }

    private List<Entry> safChildren(Uri tree, String parentDocId, boolean hidden)
            throws Exception {
        Uri childrenUri = DocumentsContract
                .buildChildDocumentsUriUsingTree(tree, parentDocId);
        String[] projection = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED};
        List<Entry> out = new ArrayList<>();
        SimpleDateFormat fmt = new SimpleDateFormat("dd/MM/yyyy", new Locale("es", "ES"));
        try (Cursor cursor = getContentResolver()
                .query(childrenUri, projection, null, null, null)) {
            if (cursor == null) throw new IOException("Sin respuesta del proveedor");
            while (cursor.moveToNext()) {
                String docId = cursor.getString(0);
                String name = cursor.getString(1);
                String mime = cursor.getString(2);
                if (docId == null || name == null) continue;
                if (!hidden && name.startsWith(".")) continue;
                Entry e = new Entry();
                e.safId = docId;
                e.name = name;
                e.nameLower = name.toLowerCase(Locale.ROOT);
                e.file = "sd".equals(safWhich) && sdRoot != null
                        ? new File(sdRoot, name)
                        : new File(new File(root, "Android/" + safWhich), name);
                e.dir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
                e.size = e.dir || cursor.isNull(3) ? 0 : cursor.getLong(3);
                e.modified = cursor.isNull(4) ? 0 : cursor.getLong(4);
                e.perms = "—";
                e.owner = "—";
                String date = e.modified > 0 ? fmt.format(new Date(e.modified)) : "";
                if (e.dir) {
                    e.sub = "Carpeta" + (date.isEmpty() ? "" : " · " + date);
                } else if (isZipName(name)) {
                    e.sub = "ZIP · " + humanSize(e.size)
                            + (date.isEmpty() ? "" : " · " + date);
                } else {
                    e.sub = humanSize(e.size) + (date.isEmpty() ? "" : " · " + date);
                }
                fillEntryIcon(e);
                out.add(e);
            }
        }
        return out;
    }

    private String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    private void showAbout() {
        showMessage("Acerca de LogitFiles",
                "LogitFiles " + appVersion() + "\n"
                        + "Explorador de archivos con núcleo Rust para ZIP.\n\n"
                        + "Incluye Shizuku-API 13.1.5 (dev.rikka.shizuku), "
                        + "licencia Apache-2.0. "
                        + "https://github.com/RikkaApps/Shizuku-API");
    }

    private void navigateRoot(String path) {
        if (!rootMode || zipMode || privKind == PRIV_SAF) return;
        String normalized = RootShell.normalizePath(path);
        if (!normalized.equals(privBasePath)
                && !normalized.startsWith(privBasePath.equals("/")
                        ? "/" : privBasePath + "/")) {
            normalized = privBasePath;
        }
        rootPath = normalized;
        selected.clear();
        if (searchRow.getVisibility() == View.VISIBLE) showSearch(false);
        filter = "";
        refreshHeader();
        rebuildBreadcrumb();
        loadRootCurrent();
    }

    private void loadRootCurrent() {
        if (privKind == PRIV_SAF) {
            loadSafCurrent();
            return;
        }
        if (rootShell == null || !rootShell.isAlive()) {
            handleRootSessionLost("La sesión privilegiada ya no está activa.");
            return;
        }
        final PrivShell shell = rootShell;
        final String dir = rootPath;
        final boolean hidden = showHidden;
        final int sort = sortMode;
        final String activeFilter = filter;
        final int gen = ++loadGen;
        filterGen++;
        loadingBar.setVisibility(View.VISIBLE);
        new Thread(() -> {
            RootShell.Result result;
            try {
                result = shell.exec(RootShell.buildListCommand(dir, hidden), 180000);
            } catch (TimeoutException e) {
                postUi(() -> {
                    if (gen == loadGen && rootMode && !zipMode) {
                        loadingBar.setVisibility(View.GONE);
                        handleRootSessionLost("El listado tardó demasiado y la "
                                + "sesión root se cerró por seguridad.");
                    }
                });
                return;
            } catch (IOException e) {
                postUi(() -> {
                    if (gen == loadGen && rootMode && !zipMode) {
                        loadingBar.setVisibility(View.GONE);
                        handleRootSessionLost("La sesión de superusuario se cerró.");
                    }
                });
                return;
            }
            boolean readable = !result.lines.contains("__LF_NODIR__")
                    && !result.lines.contains("__LF_NOPERM__");
            List<Entry> entries = new ArrayList<>();
            if (readable) {
                SimpleDateFormat fmt = new SimpleDateFormat("dd/MM/yyyy",
                        new Locale("es", "ES"));
                for (RootShell.Item item : RootShell.parseListing(result.lines)) {
                    if (!hidden && item.name.startsWith(".")) continue;
                    entries.add(makeRootEntry(item, fmt));
                }
                sortEntries(entries, sort);
            }
            List<Entry> shown = filterEntries(entries, activeFilter);
            postUi(() -> {
                if (gen != loadGen || !rootMode || zipMode) return;
                loadingBar.setVisibility(View.GONE);
                currentReadable = readable;
                showLoaded(entries, shown, activeFilter);
            });
        }).start();
    }

    private Entry makeRootEntry(RootShell.Item item, SimpleDateFormat fmt) {
        Entry e = new Entry();
        e.file = new File(item.path);
        e.name = item.name;
        e.nameLower = item.name.toLowerCase(Locale.ROOT);
        e.dir = item.kind == 'd' || item.kind == 'L';
        e.link = item.kind == 'l' || item.kind == 'L';
        e.special = item.kind == 'o';
        e.size = e.dir ? 0 : item.size;
        e.modified = item.modified * 1000L;
        e.perms = item.perms;
        e.owner = item.owner;
        String date = item.modified > 0 ? fmt.format(new Date(e.modified)) : "";
        String linkTag = e.link ? " · enlace" : "";
        if (e.dir) {
            e.sub = "Carpeta" + linkTag + (date.isEmpty() ? "" : " · " + date);
        } else if (e.special) {
            e.sub = "Especial · " + item.perms + (date.isEmpty() ? "" : " · " + date);
        } else if (isZipName(e.name)) {
            e.sub = "ZIP · " + humanSize(e.size) + linkTag
                    + (date.isEmpty() ? "" : " · " + date);
        } else {
            e.sub = humanSize(e.size) + linkTag + (date.isEmpty() ? "" : " · " + date);
        }
        fillEntryIcon(e);
        return e;
    }

    private List<Entry> selectedEntries() {
        List<Entry> out = new ArrayList<>();
        for (Entry e : allEntries) {
            if (selected.contains(entryKey(e))) out.add(e);
        }
        return out;
    }

    private File downloadsDir() {
        return new File(root, "Download");
    }

    private File downloadLogitFilesDir() {
        File dir = new File(downloadsDir(), "LogitFiles");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    /**
     * Copia con su desde root a un destino normal (Descargas o caché privada)
     * y deja lo copiado legible. Nunca escribe dentro del sistema.
     */
    private void rootCopyPath(String src, File dest, AtomicBoolean cancel) throws Exception {
        PrivShell shell = rootShell;
        String to = RootShell.quote(dest.getAbsolutePath());
        // find no sigue enlaces: chmod -R sobre uno cambiaría permisos fuera.
        String cmd = "cp -r -- " + RootShell.quote(src) + " " + to
                + " && { find " + to + " ! -type l -exec chmod a+rX {} + 2>/dev/null; true; }";
        int code;
        try {
            code = shell.execLong(cmd, cancel).code;
        } finally {
            // dest es siempre un nombre nuevo: solo se quita la copia a medias.
            if (cancel.get() && shell.isAlive()) shell.exec("rm -rf -- " + to, 60000);
        }
        if (cancel.get()) throw new IOException("Cancelado");
        if (code != 0) throw new IOException("cp salió con código " + code);
    }

    private boolean rootSessionDead() {
        return rootShell == null || !rootShell.isAlive();
    }

    private void copyRootSelectedToDownloads() {
        copyRootEntriesToDownloads(selectedEntries(), true);
    }

    private void copyRootEntriesToDownloads(List<Entry> entries, boolean fromSelection) {
        if (entries.isEmpty()
                || (privKind != PRIV_SAF && rootSessionDead())) return;
        File base = downloadLogitFilesDir();
        AtomicBoolean cancel = new AtomicBoolean(false);
        OpDialog progress = new OpDialog("Copiando a Descargas…", false,
                () -> cancelPriv(cancel));
        progress.show();
        new Thread(() -> {
            int ok = 0;
            int skipped = 0;
            int errors = 0;
            boolean sessionLost = false;
            for (Entry e : entries) {
                if (cancel.get()) break;
                if (e.special) {
                    skipped++;
                    continue;
                }
                progress.update(0, 0, e.name);
                try {
                    File dest = FileOps.uniqueFile(new File(base, e.name));
                    if (privKind == PRIV_SAF) {
                        copySafRecursive(e.safId, dest, e.modified, cancel);
                    } else {
                        rootCopyPath(e.file.getAbsolutePath(), dest, cancel);
                    }
                    ok++;
                } catch (Exception ex) {
                    if (privKind != PRIV_SAF && rootSessionDead()) {
                        sessionLost = true;
                        break;
                    }
                    errors++;
                }
            }
            final int okF = ok;
            final int skippedF = skipped;
            final int errorsF = errors;
            final boolean lostF = sessionLost;
            progress.finish(() -> {
                if (lostF) {
                    handleRootSessionLost("La sesión privilegiada se cerró "
                            + "durante la copia.");
                    return;
                }
                if (fromSelection) clearSelection();
                String msg = okF + (okF == 1 ? " elemento copiado" : " elementos copiados")
                        + " en:\n" + base.getAbsolutePath();
                if (skippedF > 0) msg += "\nSaltados: " + skippedF
                        + " (archivos especiales del sistema)";
                if (errorsF > 0) msg += "\nCon error: " + errorsF;
                if (cancel.get()) msg += "\nCancelado: lo ya copiado se queda ahí.";
                showMessage("Copiar a Descargas", msg);
            });
        }).start();
    }

    /** Copia recursiva SAF por streams a un destino normal. */
    private void copySafRecursive(String docId, File dest, long modified,
                                  AtomicBoolean cancel) throws Exception {
        if (cancel.get()) throw new IOException("Cancelado");
        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(safTreeUri, docId);
        String mime = null;
        try (Cursor cursor = getContentResolver().query(docUri,
                new String[]{DocumentsContract.Document.COLUMN_MIME_TYPE},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) mime = cursor.getString(0);
        }
        if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
            if (!dest.exists() && !dest.mkdirs()) {
                throw new IOException("No se pudo crear la carpeta destino");
            }
            for (Entry child : safChildren(safTreeUri, docId, true)) {
                copySafRecursive(child.safId, new File(dest, child.name), child.modified, cancel);
            }
        } else {
            try (InputStream in = getContentResolver().openInputStream(docUri)) {
                if (in == null) throw new IOException("Sin acceso al archivo");
                FileOps.write(in, dest, modified, cancel);
            }
        }
    }

    /** Abre un archivo privilegiado copiándolo antes fuera (caché o Descargas). */
    private void openRootFile(Entry e, boolean asZip) {
        if (privKind != PRIV_SAF && rootSessionDead()) {
            handleRootSessionLost("La sesión privilegiada ya no está activa.");
            return;
        }
        // La identidad shell de Shizuku no puede escribir en la caché privada:
        // se copia a Descargas/LogitFiles/.abiertos. Root y SAF, a la caché.
        File cacheDir = privKind == PRIV_SHIZUKU
                ? new File(downloadLogitFilesDir(), ".abiertos")
                : new File(getCacheDir(), "rootopen");
        cacheDir.mkdirs();
        String safeName = validName(e.name) ? e.name : "archivo";
        File dest = new File(cacheDir, safeName);
        AtomicBoolean cancel = new AtomicBoolean(false);
        OpDialog progress = new OpDialog("Copiando a la caché…", false,
                () -> cancelPriv(cancel));
        progress.show();
        new Thread(() -> {
            String error = null;
            boolean sessionLost = false;
            try {
                if (dest.exists()) FileOps.deleteRecursive(dest, new AtomicBoolean(false));
                if (privKind == PRIV_SAF) {
                    copySafRecursive(e.safId, dest, 0, cancel); // fecha de hoy: cuenta para la limpieza
                } else {
                    rootCopyPath(e.file.getAbsolutePath(), dest, cancel);
                }
            } catch (Exception ex) {
                if (privKind != PRIV_SAF && rootSessionDead()) sessionLost = true;
                else error = "No se pudo copiar el archivo fuera.";
            }
            final String errorF = error;
            final boolean lostF = sessionLost;
            progress.finish(() -> {
                if (cancel.get()) {
                    toast("Cancelado");
                } else if (lostF) {
                    handleRootSessionLost("La sesión privilegiada se cerró "
                            + "durante la copia.");
                } else if (errorF != null) {
                    showMessage("No se pudo abrir", errorF);
                } else if (asZip) {
                    zipFromRoot = true;
                    zipDisplayPath = privKind == PRIV_SAF
                            ? privDisplayPath() + "/" + e.name
                            : e.file.getAbsolutePath();
                    openZipInternal(dest);
                } else {
                    openFile(dest);
                }
            });
        }).start();
    }

    private void showRootItemMenu(Entry e) {
        List<SheetAction> actions = new ArrayList<>();
        if (!e.special) {
            actions.add(new SheetAction(
                    e.dir ? "Abrir carpeta" : "Abrir",
                    e.dir ? null : privKind == PRIV_SHIZUKU
                            ? "Se copia antes a Descargas/LogitFiles"
                            : "Se copia antes a la caché de la app",
                    () -> {
                        if (e.dir && privKind == PRIV_SAF) openSafFolder(e);
                        else if (e.dir) navigateRoot(e.file.getAbsolutePath());
                        else openRootFile(e, isZipName(e.name));
                    }));
            actions.add(new SheetAction("Copiar a Descargas",
                    "A Descargas/LogitFiles",
                    () -> copyRootEntriesToDownloads(
                            Collections.singletonList(e), false)));
            actions.add(new SheetAction("Comprimir en ZIP",
                    "El ZIP se guarda en Descargas",
                    () -> askCompressFor(Collections.singletonList(e.file), true)));
        }
        actions.add(new SheetAction("Propiedades", null,
                () -> showRootProperties(Collections.singletonList(e))));
        showSheet(e.name, actions);
    }

    private String symbolicPerms(String perms) {
        if (perms == null || perms.length() < 3) return perms == null ? "?" : perms;
        String digits = perms.substring(perms.length() - 3);
        StringBuilder out = new StringBuilder();
        String letters = "rwx";
        for (int i = 0; i < 3; i++) {
            int v = Character.getNumericValue(digits.charAt(i));
            if (v < 0 || v > 7) return perms;
            for (int b = 0; b < 3; b++) {
                out.append((v & (4 >> b)) != 0 ? letters.charAt(b) : '-');
            }
        }
        return out + " (" + perms + ")";
    }

    private void showRootProperties(List<Entry> entries) {
        if (entries.isEmpty()) return;
        if (entries.size() > 1) {
            long total = 0;
            int folders = 0;
            for (Entry e : entries) {
                if (e.dir) folders++;
                else total += e.size;
            }
            showMessage("Propiedades",
                    entries.size() + " elementos seleccionados"
                            + "\nArchivos: " + humanSize(total)
                            + (folders > 0
                                    ? "\nCarpetas: " + folders
                                            + " (su tamaño no se suma aquí)"
                                    : ""));
            return;
        }
        Entry e = entries.get(0);
        TextView text = makeText("", 15, TEXT, false);
        text.setPadding(dp(20), dp(14), dp(20), dp(6));
        String date = e.modified > 0
                ? new SimpleDateFormat("dd/MM/yyyy HH:mm", new Locale("es", "ES"))
                        .format(new Date(e.modified))
                : "—";
        String base = "Nombre: " + e.name
                + "\nRuta: " + (privKind == PRIV_SAF
                        ? privDisplayPath() + "/" + e.name
                        : e.file.getAbsolutePath())
                + "\nTipo: " + (e.dir ? "Carpeta"
                        : e.special ? "Archivo especial" : typeName(e.name))
                + (e.link ? " (enlace simbólico)" : "")
                + "\nTamaño: " + (e.dir ? "— (carpeta)" : humanSize(e.size))
                + "\nPermisos: " + symbolicPerms(e.perms)
                + "\nDueño: " + (e.owner == null ? "?" : e.owner)
                + "\nModificado: " + date;
        text.setText(base);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Propiedades")
                .setView(text)
                .setPositiveButton("Vale", null)
                .create();
        dialog.show();
        if (e.dir && privKind == PRIV_SAF) {
            new Thread(() -> {
                try {
                    int count = safChildren(safTreeUri, e.safId, true).size();
                    postUi(() -> {
                        if (dialog.isShowing()) {
                            text.setText(base + "\nContenido directo: " + count
                                    + " elementos");
                        }
                    });
                } catch (Exception ignored) {
                }
            }).start();
        } else if ((e.link || e.dir) && !rootSessionDead()) {
            PrivShell shell = rootShell;
            new Thread(() -> {
                String extra = "";
                try {
                    if (e.link) {
                        RootShell.Result r = shell.exec(
                                "readlink " + RootShell.quote(e.file.getAbsolutePath()),
                                10000);
                        if (!r.lines.isEmpty()) {
                            extra += "\nApunta a: " + r.lines.get(0);
                        }
                    }
                    if (e.dir) {
                        RootShell.Result r = shell.exec(
                                "ls -A " + RootShell.quote(e.file.getAbsolutePath())
                                        + " | wc -l", 15000);
                        if (!r.lines.isEmpty()) {
                            extra += "\nContenido directo: "
                                    + r.lines.get(0).trim() + " elementos";
                        }
                    }
                } catch (Exception ignored) {
                }
                final String extraF = extra;
                if (!extraF.isEmpty()) {
                    postUi(() -> {
                        if (dialog.isShowing()) text.setText(base + extraF);
                    });
                }
            }).start();
        }
    }

    private void showRootFolderProperties() {
        if (privKind == PRIV_SAF) {
            String path = privDisplayPath();
            TextView safText = makeText("Ruta: " + path
                    + "\nTipo: Carpeta concedida (solo lectura)", 15, TEXT, false);
            safText.setPadding(dp(20), dp(14), dp(20), dp(6));
            AlertDialog safDialog = new AlertDialog.Builder(this)
                    .setTitle("Propiedades de la carpeta")
                    .setView(safText)
                    .setPositiveButton("Vale", null)
                    .create();
            safDialog.show();
            String docId = safStack.get(safStack.size() - 1).docId;
            new Thread(() -> {
                try {
                    int count = safChildren(safTreeUri, docId, true).size();
                    postUi(() -> {
                        if (safDialog.isShowing()) {
                            safText.setText("Ruta: " + path
                                    + "\nTipo: Carpeta concedida (solo lectura)"
                                    + "\nContenido directo: " + count + " elementos");
                        }
                    });
                } catch (Exception ignored) {
                }
            }).start();
            return;
        }
        TextView text = makeText("Ruta: " + rootPath + "\nTipo: Carpeta ("
                + (privKind == PRIV_SHIZUKU ? "Shizuku" : "root") + ")"
                + "\nConsultando permisos…", 15, TEXT, false);
        text.setPadding(dp(20), dp(14), dp(20), dp(6));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Propiedades de la carpeta")
                .setView(text)
                .setPositiveButton("Vale", null)
                .create();
        dialog.show();
        if (rootSessionDead()) return;
        PrivShell shell = rootShell;
        String path = rootPath;
        new Thread(() -> {
            String msg = "Ruta: " + path + "\nTipo: Carpeta (root)";
            try {
                RootShell.Result r = shell.exec(
                        "stat -c '%a\t%U\t%Y' -- " + RootShell.quote(path), 10000);
                if (!r.lines.isEmpty()) {
                    String[] f = r.lines.get(0).split("\t", -1);
                    if (f.length >= 3) {
                        msg += "\nPermisos: " + symbolicPerms(f[0])
                                + "\nDueño: " + f[1];
                        long mtime = parseLong(f[2]);
                        if (mtime > 0) {
                            msg += "\nModificado: " + new SimpleDateFormat(
                                    "dd/MM/yyyy HH:mm", new Locale("es", "ES"))
                                    .format(new Date(mtime * 1000L));
                        }
                    }
                }
                RootShell.Result count = shell.exec(
                        "ls -A " + RootShell.quote(path) + " | wc -l", 15000);
                if (!count.lines.isEmpty()) {
                    msg += "\nContenido directo: " + count.lines.get(0).trim()
                            + " elementos";
                }
            } catch (Exception ignored) {
            }
            final String msgF = msg;
            postUi(() -> {
                if (dialog.isShowing()) text.setText(msgF);
            });
        }).start();
    }

    /** Comprime desde root: copia previa a caché privada y ZIP en Descargas. */
    private void runCompressRoot(List<File> files, File dest, int level) {
        AtomicBoolean cancel = new AtomicBoolean(false);
        OpDialog progress = new OpDialog("Comprimiendo…", true, () -> {
            cancelPriv(cancel);
            NativeCore.nativeCancel();
        });
        progress.show();
        new Thread(() -> {
            // Shizuku (shell) no escribe en la caché privada: staging en
            // Descargas/LogitFiles y limpieza al terminar.
            File cacheBase = privKind == PRIV_SHIZUKU
                    ? new File(downloadLogitFilesDir(),
                            ".tmp-zip-" + System.currentTimeMillis())
                    : new File(getCacheDir(), "rootzip-" + System.currentTimeMillis());
            cacheBase.mkdirs();
            List<String> cachePaths = new ArrayList<>();
            int skipped = 0;
            boolean sessionLost = false;
            Map<String, Entry> byPath = new LinkedHashMap<>();
            for (Entry e : allEntries) byPath.put(e.file.getAbsolutePath(), e);
            for (File f : files) {
                if (cancel.get()) break;
                Entry e = byPath.get(f.getAbsolutePath());
                if (e != null && e.special) {
                    skipped++;
                    continue;
                }
                progress.update(0, 0, "Copiando " + f.getName() + "…");
                try {
                    File cached = FileOps.uniqueFile(new File(cacheBase, f.getName()));
                    if (privKind == PRIV_SAF && e != null && e.safId != null) {
                        copySafRecursive(e.safId, cached, e.modified, cancel);
                    } else {
                        rootCopyPath(f.getAbsolutePath(), cached, cancel);
                    }
                    cachePaths.add(cached.getAbsolutePath());
                } catch (Exception ex) {
                    if (privKind != PRIV_SAF && rootSessionDead()) {
                        sessionLost = true;
                        break;
                    }
                    skipped++;
                }
            }
            String result = null;
            if (!sessionLost && !cancel.get() && !cachePaths.isEmpty()) {
                if (dest.getParentFile() != null) dest.getParentFile().mkdirs();
                try {
                    result = NativeCore.nativeCompress(
                            cachePaths.toArray(new String[0]),
                            dest.getAbsolutePath(), level,
                            (done, total, name) -> progress.update(done, total, name));
                } catch (Throwable t) {
                    result = "ERROR|Error interno al comprimir.";
                }
            }
            // Limpieza con la misma identidad que copió; rm no sigue enlaces.
            try {
                if (privKind != PRIV_SAF && !rootSessionDead()) {
                    rootShell.exec("rm -rf -- "
                            + RootShell.quote(cacheBase.getAbsolutePath()), 120000);
                }
            } catch (Exception ignored) {
            }
            FileOps.deleteRecursive(cacheBase, new AtomicBoolean(false));
            final String r = result;
            final int skippedF = skipped;
            final boolean lostF = sessionLost;
            progress.finish(() -> {
                if (lostF) {
                    handleRootSessionLost("La sesión privilegiada se cerró "
                            + "durante la copia.");
                    return;
                }
                if (cancel.get()) {
                    toast("Compresión cancelada");
                    return;
                }
                if (r == null) {
                    showMessage("No se pudo comprimir",
                            "No había nada que comprimir (archivos especiales "
                                    + "o sin acceso).");
                    return;
                }
                String[] parts = r.split("\\|", -1);
                if (parts.length >= 4 && parts[0].equals("OK")) {
                    clearSelection();
                    String msg = "ZIP creado en Descargas:\n" + dest.getAbsolutePath()
                            + "\n" + parts[1] + " archivos · "
                            + humanSize(dest.length());
                    int totalSkipped = skippedF + (int) parseLong(parts[3]);
                    if (totalSkipped > 0) {
                        msg += "\nSaltados: " + totalSkipped
                                + " (especiales, enlaces o sin permiso)";
                    }
                    showMessage("Listo", msg);
                } else {
                    String error = parts.length >= 2 ? parts[1]
                            : "No se pudo comprimir.";
                    if (error.startsWith("Cancelado")) toast("Compresión cancelada");
                    else showMessage("No se pudo comprimir", error);
                }
            });
        }).start();
    }

    // ---------- Visor ZIP (sin extraer) ----------
    private void openZip(File file) {
        zipFromRoot = false;
        zipDisplayPath = file.getAbsolutePath();
        openZipInternal(file);
    }

    private void openZipInternal(File file) {
        explorerDirty = true;
        zipMode = true;
        zipFile = file;
        zipPrefix = "";
        zipLoading = true;
        zipAll = new ArrayList<>();
        shownZip = new ArrayList<>();
        selected.clear();
        if (searchRow.getVisibility() == View.VISIBLE) showSearch(false);
        filter = "";
        refreshHeader();
        rebuildBreadcrumb();
        adapter.notifyDataSetChanged();
        updateEmpty();
        loadingBar.setVisibility(View.VISIBLE);
        final int gen = ++zipGen;
        new Thread(() -> {
            String result;
            try {
                result = NativeCore.nativeListZip(file.getAbsolutePath());
            } catch (Throwable t) {
                result = "ERROR|Error interno al abrir el ZIP.";
            }
            List<ZipItem> entries = new ArrayList<>();
            String error = null;
            if (result != null && (result.equals("OK") || result.startsWith("OK\n"))) {
                String[] lines = result.split("\n", -1);
                for (int i = 1; i < lines.length; i++) {
                    if (lines[i].isEmpty()) continue;
                    String[] fields = lines[i].split("\t", -1);
                    if (fields.length < 4) continue;
                    String name = unescapeField(fields[0]);
                    if (name.isEmpty() || name.startsWith("/") || name.contains("../")
                            || name.equals("..")) {
                        continue; // ruta no segura: ni se muestra
                    }
                    ZipItem item = new ZipItem();
                    item.path = name;
                    item.dir = fields[3].equals("1") || name.endsWith("/");
                    item.size = parseLong(fields[1]);
                    item.compressed = parseLong(fields[2]);
                    entries.add(item);
                }
            } else {
                error = result != null && result.startsWith("ERROR|")
                        ? result.substring(6) : "No se pudo abrir el ZIP.";
            }
            final String errorF = error;
            List<ZipItem> shown = error == null
                    ? computeZipShown(entries, "", "") : new ArrayList<>();
            postUi(() -> {
                if (gen != zipGen || !zipMode) return;
                loadingBar.setVisibility(View.GONE);
                if (errorF != null) {
                    exitZip();
                    showMessage("No se pudo abrir el ZIP", errorF);
                    return;
                }
                zipLoading = false;
                zipAll = entries;
                shownZip = shown;
                refreshHeader();
                adapter.notifyDataSetChanged();
                updateEmpty();
                if (!filter.isEmpty()) refreshZipShown(); // se escribió mientras cargaba
            });
        }).start();
    }

    private void exitZip() {
        boolean wasFromRoot = zipFromRoot;
        zipGen++;
        zipLoading = false;
        loadingBar.setVisibility(View.GONE);
        zipMode = false;
        zipFile = null;
        zipPrefix = "";
        zipAll = new ArrayList<>();
        shownZip = new ArrayList<>();
        zipFromRoot = false;
        zipDisplayPath = null;
        if (searchRow.getVisibility() == View.VISIBLE) showSearch(false);
        filter = "";
        refreshHeader();
        if (wasFromRoot && rootMode) {
            // Volver al listado root tal cual estaba, sin tocar Interno.
            rebuildBreadcrumb();
            adapter.notifyDataSetChanged();
            updateEmpty();
            return;
        }
        updateTabs(false);
        rebuildBreadcrumb();
        adapter.notifyDataSetChanged();
        if (explorerDirty) {
            explorerDirty = false;
            loadCurrent();
        } else {
            updateEmpty();
        }
    }

    private void setZipPrefix(String prefix) {
        zipPrefix = prefix;
        if (searchRow.getVisibility() == View.VISIBLE) showSearch(false);
        filter = "";
        refreshHeader();
        rebuildBreadcrumb();
        refreshZipShown();
    }

    private void refreshZipShown() {
        if (zipLoading) return; // al terminar de cargar se aplica el filtro
        final List<ZipItem> snapshot = zipAll;
        final String prefix = zipPrefix;
        final String activeFilter = filter;
        final int gen = ++zipGen;
        new Thread(() -> {
            List<ZipItem> shown = computeZipShown(snapshot, prefix, activeFilter);
            postUi(() -> {
                if (gen != zipGen || !zipMode) return;
                shownZip = shown;
                adapter.notifyDataSetChanged();
                updateEmpty();
            });
        }).start();
    }

    /** Hijos directos del prefijo, o coincidencias en todo el ZIP si se busca. */
    private List<ZipItem> computeZipShown(List<ZipItem> all, String prefix,
                                          String activeFilter) {
        List<ZipItem> out = new ArrayList<>();
        if (!activeFilter.isEmpty()) {
            for (ZipItem e : all) {
                String display = displayName(e.path);
                if (display.toLowerCase(Locale.ROOT).contains(activeFilter)) {
                    ZipItem copy = e.copy();
                    copy.name = display;
                    copy.nameLower = display.toLowerCase(Locale.ROOT);
                    String parent = parentPath(e.path);
                    copy.sub = (parent.isEmpty() ? "" : parent + " · ")
                            + (e.dir ? "Carpeta" : humanSize(e.size));
                    fillZipIcon(copy);
                    out.add(copy);
                }
            }
        } else {
            Map<String, ZipItem> folders = new LinkedHashMap<>();
            for (ZipItem e : all) {
                if (!e.path.startsWith(prefix)) continue;
                String rest = e.path.substring(prefix.length());
                if (rest.isEmpty()) continue;
                int slash = rest.indexOf('/');
                if (slash >= 0) {
                    String seg = rest.substring(0, slash);
                    ZipItem folder = folders.get(seg);
                    if (folder == null) {
                        folder = new ZipItem();
                        folder.path = prefix + seg + "/";
                        folder.dir = true;
                        folder.name = seg;
                        folder.nameLower = seg.toLowerCase(Locale.ROOT);
                        fillZipIcon(folder);
                        folders.put(seg, folder);
                    }
                    if (!e.dir) {
                        folder.count++;
                        folder.size += e.size;
                    }
                } else {
                    ZipItem copy = e.copy();
                    copy.name = rest;
                    copy.nameLower = rest.toLowerCase(Locale.ROOT);
                    copy.sub = humanSize(e.size);
                    fillZipIcon(copy);
                    out.add(copy);
                }
            }
            for (ZipItem folder : folders.values()) {
                folder.sub = folder.count == 0 ? "Carpeta"
                        : "Carpeta · " + folder.count
                                + (folder.count == 1 ? " archivo" : " archivos")
                                + " · " + humanSize(folder.size);
                out.add(folder);
            }
        }
        Collections.sort(out, (a, b) -> {
            if (a.dir != b.dir) return a.dir ? -1 : 1;
            return a.nameLower.compareTo(b.nameLower);
        });
        return out;
    }

    private void fillZipIcon(ZipItem item) {
        if (item.dir) {
            item.iconRes = R.drawable.ic_folder;
            item.tint = Color.parseColor("#F5C542");
            item.iconBg = Color.parseColor("#2E2A18");
            return;
        }
        String ext = extensionOf(item.name);
        item.iconRes = R.drawable.ic_file;
        item.tint = MUTED;
        item.iconBg = CARD;
        if (ext.equals("zip")) {
            item.iconRes = R.drawable.ic_zip;
            item.tint = ACCENT_TEXT;
            item.iconBg = Color.parseColor("#123332");
        } else if (isOneOf(ext, "jpg", "jpeg", "png", "gif", "webp", "heic", "bmp")) {
            item.iconRes = R.drawable.ic_image;
            item.tint = Color.parseColor("#C084FC");
            item.iconBg = Color.parseColor("#2A1E3A");
        } else if (isOneOf(ext, "mp3", "wav", "ogg", "opus", "flac", "m4a")) {
            item.iconRes = R.drawable.ic_audio;
            item.tint = Color.parseColor("#F472B6");
            item.iconBg = Color.parseColor("#331E2A");
        } else if (isOneOf(ext, "mp4", "mkv", "webm", "avi", "mov")) {
            item.iconRes = R.drawable.ic_video;
            item.tint = Color.parseColor("#F87171");
            item.iconBg = Color.parseColor("#331E1E");
        }
    }

    private String displayName(String path) {
        String trimmed = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        int slash = trimmed.lastIndexOf('/');
        return slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
    }

    private String parentPath(String path) {
        String trimmed = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        int slash = trimmed.lastIndexOf('/');
        return slash >= 0 ? trimmed.substring(0, slash) : "";
    }

    private void showZipItemMenu(ZipItem item) {
        List<SheetAction> actions = new ArrayList<>();
        actions.add(new SheetAction(
                item.dir ? "Extraer esta carpeta" : "Extraer este archivo",
                extractsToDownloads() ? "Se guardará en Descargas/LogitFiles"
                        : "Se guardará junto al ZIP",
                () -> askExtractEntry(item)));
        actions.add(new SheetAction("Propiedades", null, () -> {
            String msg = "Nombre: " + item.name
                    + "\nRuta en el ZIP: " + item.path
                    + "\nTipo: " + (item.dir ? "Carpeta" : typeName(item.name));
            if (!item.dir) {
                msg += "\nTamaño: " + humanSize(item.size)
                        + "\nComprimido: " + humanSize(item.compressed);
            }
            showMessage("Propiedades", msg);
        }));
        showSheet(item.name, actions);
    }

    private void showZipProperties() {
        long total = 0;
        long files = 0;
        for (ZipItem e : zipAll) {
            if (!e.dir) {
                files++;
                total += e.size;
            }
        }
        showMessage("Propiedades del ZIP",
                "Nombre: " + zipFile.getName()
                        + "\nRuta: " + (zipDisplayPath != null
                                ? zipDisplayPath : zipFile.getAbsolutePath())
                        + "\nTamaño del ZIP: " + humanSize(zipFile.length())
                        + "\nContenido: " + files + " archivos · " + humanSize(total)
                        + " sin comprimir");
    }

    /**
     * Un ZIP recibido de otra app o abierto con root está en una caché que el
     * usuario no puede ver: lo que se extraiga va a Descargas/LogitFiles.
     */
    private boolean extractsToDownloads() {
        return zipFromRoot || !isUnderStorage(zipFile);
    }

    private void showExtractOptions() {
        if (zipFile == null) return;
        File parent = extractsToDownloads() ? downloadLogitFilesDir() : zipFile.getParentFile();
        String hereLabel = extractsToDownloads() ? "Extraer en Descargas/LogitFiles" : "Extraer aquí";
        String stem = FileOps.stripExtension(zipFile.getName());
        List<SheetAction> actions = new ArrayList<>();
        actions.add(new SheetAction("Extraer en carpeta «" + stem + "»",
                "En una carpeta nueva", () -> {
                    File dest = FileOps.uniqueFile(new File(parent, stem));
                    runExtract(zipFile, dest, 0, null);
                }));
        actions.add(new SheetAction(hereLabel,
                "Saltando los que ya existan",
                () -> runExtract(zipFile, parent, 0, null)));
        actions.add(new SheetAction(hereLabel,
                "Renombrando si ya existen",
                () -> runExtract(zipFile, parent, 2, null)));
        actions.add(new SheetAction(hereLabel,
                "Sobrescribiendo los que ya existan", () ->
                        new AlertDialog.Builder(this)
                                .setTitle("Sobrescribir")
                                .setMessage("Los archivos que ya existan con el mismo "
                                        + "nombre se reemplazarán. ¿Seguro?")
                                .setPositiveButton("Sí, sobrescribir",
                                        (d, w) -> runExtract(zipFile, parent, 1, null))
                                .setNegativeButton("Cancelar", null)
                                .show()));
        showSheet("Extraer " + zipFile.getName(), actions);
    }

    private void askExtractEntry(ZipItem item) {
        File parent = extractsToDownloads() ? downloadLogitFilesDir() : zipFile.getParentFile();
        File target = new File(parent, item.name);
        if (!target.exists()) {
            runExtract(zipFile, parent, 0, item.path);
            return;
        }
        List<SheetAction> actions = new ArrayList<>();
        actions.add(new SheetAction("Renombrar el nuevo", null,
                () -> runExtract(zipFile, parent, 2, item.path)));
        actions.add(new SheetAction("Sobrescribir el que hay", null,
                () -> runExtract(zipFile, parent, 1, item.path)));
        showSheet("Ya existe «" + item.name + "»", actions);
    }

    /** prefix null = ZIP entero; si no, solo ese archivo/carpeta interna. */
    private void runExtract(File zip, File dest, int mode, String prefix) {
        OpDialog progress = new OpDialog("Extrayendo…", true,
                () -> NativeCore.nativeCancel());
        progress.show();
        new Thread(() -> {
            String result;
            try {
                result = prefix == null
                        ? NativeCore.nativeExtract(zip.getAbsolutePath(),
                                dest.getAbsolutePath(), mode,
                                (done, total, name) -> progress.update(done, total, name))
                        : NativeCore.nativeExtractEntry(zip.getAbsolutePath(),
                                dest.getAbsolutePath(), prefix, mode,
                                (done, total, name) -> progress.update(done, total, name));
            } catch (Throwable t) {
                result = "ERROR|Error interno al extraer.";
            }
            final String r = result;
            progress.finish(() -> {
                explorerDirty = true;
                String[] parts = r == null ? new String[0] : r.split("\\|", -1);
                if (parts.length >= 4 && parts[0].equals("OK")) {
                    String msg = parts[1] + " archivos extraídos en:\n"
                            + dest.getAbsolutePath();
                    if (!parts[3].equals("0")) {
                        msg += "\nSaltados: " + parts[3]
                                + " (ya existían o ruta no segura)";
                    }
                    long failed = parts.length >= 5 ? parseLong(parts[4]) : 0;
                    if (failed > 0) {
                        msg += "\nCon error: " + failed + " (dañados, con "
                                + "contraseña o en un formato no compatible)";
                    }
                    showMessage(failed > 0 ? "Extracción incompleta" : "Listo", msg);
                } else {
                    String error = parts.length >= 2 ? parts[1] : "No se pudo extraer.";
                    if (error.startsWith("Cancelado")) toast("Extracción cancelada");
                    else showMessage("No se pudo extraer", error);
                }
            });
        }).start();
    }

    // ---------- Comprimir (Rust) ----------
    private void askCompress() {
        if (!rootMode) {
            askCompressFor(selectedFiles(), false);
            return;
        }
        // En SAF las claves de selección no son rutas: se usan las entradas.
        List<File> files = new ArrayList<>();
        for (Entry e : selectedEntries()) files.add(e.file);
        askCompressFor(files, true);
    }

    private void askCompressFor(List<File> files, boolean fromRoot) {
        if (files.isEmpty()) return;
        String suggested = files.size() == 1
                ? FileOps.stripExtension(files.get(0).getName()) : "archivo";
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));
        EditText input = dialogInput(suggested);
        input.setHint("Nombre del ZIP");
        box.addView(input);
        TextView levelLabel = makeText("Nivel de compresión", 14, MUTED, true);
        levelLabel.setPadding(0, dp(12), 0, dp(2));
        box.addView(levelLabel);
        RadioGroup levels = new RadioGroup(this);
        String[] names = {"Rápido", "Normal", "Máximo"};
        int[] values = {1, 6, 9};
        for (int i = 0; i < names.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setText(names[i]);
            rb.setTextColor(TEXT);
            rb.setId(i + 1);
            if (i == 0) rb.setChecked(true); // Rápido preseleccionado
            levels.addView(rb);
        }
        box.addView(levels);
        TextView where = makeText(fromRoot
                ? "Se guardará en Descargas. Primero se copia a la caché de la app."
                : "Se guardará en esta carpeta.", 13, MUTED, false);
        where.setPadding(0, dp(8), 0, 0);
        box.addView(where);

        new AlertDialog.Builder(this)
                .setTitle("Comprimir en ZIP")
                .setView(box)
                .setPositiveButton("Comprimir", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (!validName(name)) {
                        toast("Nombre no válido");
                        return;
                    }
                    if (!name.toLowerCase(Locale.ROOT).endsWith(".zip")) name += ".zip";
                    int checked = levels.getCheckedRadioButtonId();
                    int level = checked > 0 ? values[checked - 1] : 1;
                    File dest = new File(fromRoot ? downloadsDir() : current, name);
                    if (dest.exists()) {
                        String finalName = name;
                        new AlertDialog.Builder(this)
                                .setTitle("Ya existe «" + finalName + "»")
                                .setMessage("Ya existe un ZIP con ese nombre.")
                                .setPositiveButton("Sobrescribir",
                                        (d2, w2) -> {
                                            if (fromRoot) runCompressRoot(files, dest, level);
                                            else runCompress(files, dest, level);
                                        })
                                .setNeutralButton("Guardar con otro nombre",
                                        (d2, w2) -> {
                                            if (fromRoot) {
                                                runCompressRoot(files, FileOps.uniqueFile(dest), level);
                                            } else {
                                                runCompress(files, FileOps.uniqueFile(dest), level);
                                            }
                                        })
                                .setNegativeButton("Cancelar", null)
                                .show();
                    } else if (fromRoot) {
                        runCompressRoot(files, dest, level);
                    } else {
                        runCompress(files, dest, level);
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void runCompress(List<File> files, File dest, int level) {
        String[] paths = new String[files.size()];
        for (int i = 0; i < files.size(); i++) paths[i] = files.get(i).getAbsolutePath();
        OpDialog progress = new OpDialog("Comprimiendo…", true,
                () -> NativeCore.nativeCancel());
        progress.show();
        new Thread(() -> {
            String result;
            try {
                result = NativeCore.nativeCompress(paths, dest.getAbsolutePath(), level,
                        (done, total, name) -> progress.update(done, total, name));
            } catch (Throwable t) {
                result = "ERROR|Error interno al comprimir.";
            }
            final String r = result;
            progress.finish(() -> {
                String[] parts = r == null ? new String[0] : r.split("\\|", -1);
                if (parts.length >= 4 && parts[0].equals("OK")) {
                    clearSelection();
                    loadCurrent();
                    String msg = "ZIP creado: " + dest.getName()
                            + "\n" + parts[1] + " archivos · " + humanSize(dest.length());
                    if (!parts[3].equals("0")) {
                        msg += "\nSaltados: " + parts[3] + " (enlaces o sin permiso)";
                    }
                    showMessage("Listo", msg);
                } else {
                    String error = parts.length >= 2 ? parts[1] : "No se pudo comprimir.";
                    if (error.startsWith("Cancelado")) toast("Compresión cancelada");
                    else showMessage("No se pudo comprimir", error);
                }
            });
        }).start();
    }

    // ---------- Copiar / mover / borrar ----------
    private void setClipboard(boolean cut) {
        if (rootMode) return;
        clipboard = selectedFiles();
        clipboardCut = cut;
        clearSelection();
        toast(cut ? "Listo para mover" : "Copiado");
    }

    private void askPaste() {
        if (rootMode) return;
        if (clipboard == null || clipboard.isEmpty()) return;
        boolean conflict = false;
        for (File f : clipboard) {
            if (new File(current, f.getName()).exists()) conflict = true;
        }
        if (!conflict) {
            runPaste(FileOps.SKIP);
            return;
        }
        showConflictSheet(this::runPaste);
    }

    /** policy: FileOps.SKIP, RENAME u OVERWRITE */
    private void runPaste(int policy) {
        List<File> sources = new ArrayList<>(clipboard);
        boolean cut = clipboardCut;
        File destDir = current;
        AtomicBoolean cancel = new AtomicBoolean(false);
        OpDialog progress = new OpDialog(cut ? "Moviendo…" : "Copiando…", false,
                () -> cancel.set(true));
        progress.show();
        new Thread(() -> {
            int[] counts = new int[3];
            for (File src : sources) {
                if (cancel.get()) break;
                progress.update(0, 0, src.getName());
                counts[FileOps.paste(src, destDir, policy, cut, cancel).ordinal()]++;
            }
            progress.finish(() -> {
                if (cut && counts[2] == 0 && !cancel.get()) clipboard = null;
                loadCurrent();
                toast(pasteSummary(counts, cut, cancel.get()));
            });
        }).start();
    }

    private void askDelete() {
        if (rootMode) return;
        List<File> files = selectedFiles();
        if (files.isEmpty()) return;
        new AlertDialog.Builder(this)
                .setTitle("Borrar")
                .setMessage("Se borrarán " + files.size()
                        + (files.size() == 1 ? " elemento" : " elementos")
                        + " para siempre. No va a ninguna papelera. ¿Seguro?")
                .setPositiveButton("Borrar", (d, w) -> runDelete(files))
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void runDelete(List<File> files) {
        AtomicBoolean cancel = new AtomicBoolean(false);
        OpDialog progress = new OpDialog("Borrando…", false, () -> cancel.set(true));
        progress.show();
        new Thread(() -> {
            int ok = 0;
            int errors = 0;
            for (File f : files) {
                if (cancel.get()) break;
                progress.update(0, 0, f.getName());
                if (FileOps.deleteRecursive(f, cancel)) ok++;
                else errors++;
            }
            final int okF = ok;
            final int errF = errors;
            progress.finish(() -> {
                clearSelection();
                loadCurrent();
                toast(okF + " borrados" + (errF > 0 ? " · " + errF + " con error" : ""));
            });
        }).start();
    }

    // ---------- Utilidades ----------
    private long[] folderStats(File dir) {
        long[] stats = new long[3];
        File[] children = dir.listFiles();
        if (children == null) return stats;
        for (File child : children) {
            if (child.isDirectory()) {
                stats[2]++;
                long[] sub = folderStats(child);
                stats[0] += sub[0];
                stats[1] += sub[1];
                stats[2] += sub[2];
            } else {
                stats[0] += child.length();
                stats[1]++;
            }
        }
        return stats;
    }

    private String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private boolean isOneOf(String value, String... options) {
        for (String o : options) if (o.equals(value)) return true;
        return false;
    }

    private String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        String[] units = {"KB", "MB", "GB", "TB"};
        double value = bytes;
        int unit = -1;
        while (value >= 1024 && unit < units.length - 1) {
            value /= 1024;
            unit++;
        }
        return String.format(new Locale("es", "ES"), "%.1f %s", value, units[unit]);
    }

    private String typeName(String name) {
        String ext = extensionOf(name);
        if (ext.equals("zip")) return "Archivo ZIP";
        if (ext.equals("apk")) return "Aplicación Android (APK)";
        if (isOneOf(ext, "jpg", "jpeg", "png", "gif", "webp", "heic", "bmp")) return "Imagen";
        if (isOneOf(ext, "mp3", "wav", "ogg", "opus", "flac", "m4a")) return "Audio";
        if (isOneOf(ext, "mp4", "mkv", "webm", "avi", "mov")) return "Vídeo";
        if (ext.equals("pdf")) return "Documento PDF";
        if (isOneOf(ext, "txt", "md", "log", "json", "xml")) return "Texto";
        return ext.isEmpty() ? "Archivo" : "Archivo ." + ext;
    }

    private long parseLong(String text) {
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private String unescapeField(String text) {
        return text.replace("%09", "\t").replace("%0A", "\n")
                .replace("%0D", "\r").replace("%25", "%");
    }

    // ---------- Diálogo de progreso ----------
    private class OpDialog {
        private final AlertDialog dialog;
        private final ProgressBar bar;
        private final TextView status;
        private final boolean determinate;
        private final Runnable onCancel;
        private long lastUpdate = 0;
        private boolean cancelling = false;
        /** Ampara la operación con OpService mientras dure. */
        boolean keepAlive = true;
        /** Cierra al cancelar, sin esperar a que el trabajo termine. */
        boolean closeOnCancel = false;

        OpDialog(String title, boolean determinate, Runnable onCancel) {
            this.determinate = determinate;
            this.onCancel = onCancel;
            LinearLayout box = new LinearLayout(MainActivity.this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(20), dp(14), dp(20), dp(6));
            bar = new ProgressBar(MainActivity.this, null,
                    android.R.attr.progressBarStyleHorizontal);
            bar.setIndeterminate(!determinate);
            bar.setMax(1000);
            box.addView(bar);
            status = makeText("Preparando…", 13, MUTED, false);
            status.setPadding(0, dp(10), 0, 0);
            box.addView(status);
            dialog = new AlertDialog.Builder(MainActivity.this)
                    .setTitle(title)
                    .setView(box)
                    .setCancelable(false)
                    .setNegativeButton("Cancelar", null)
                    .create();
        }

        void show() {
            activeOps.add(this);
            if (keepAlive) OpService.begin(getApplicationContext());
            dialog.show();
            // Sigue abierto hasta que el trabajo pare de verdad.
            Button button = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
            button.setOnClickListener(v -> {
                cancelling = true;
                button.setEnabled(false);
                status.setText("Cancelando…");
                onCancel.run();
                if (closeOnCancel) dismiss();
            });
        }

        void dismiss() {
            activeOps.remove(this);
            if (dialog.isShowing()) dialog.dismiss();
        }

        /** Fin del trabajo: `result` solo corre si la pantalla sigue viva. */
        void finish(Runnable result) {
            main.post(() -> {
                if (keepAlive) OpService.end(getApplicationContext());
                if (isDestroyed()) return;
                dismiss();
                result.run();
            });
        }

        void update(long done, long total, String name) {
            long now = System.currentTimeMillis();
            if (now - lastUpdate < 120 && done < total) return;
            lastUpdate = now;
            postUi(() -> {
                if (!dialog.isShowing() || cancelling) return;
                if (determinate && total > 0) {
                    int pct = (int) Math.min(100, done * 100 / total);
                    bar.setProgress((int) (done * 1000 / total));
                    status.setText(pct + "% · " + humanSize(done) + " de " + humanSize(total)
                            + (name == null || name.isEmpty() ? "" : "\n" + name));
                } else if (name != null && !name.isEmpty()) {
                    status.setText(name);
                }
            });
        }
    }

    // ---------- Modelos con textos precalculados ----------
    private static class Entry {
        File file;
        String name;
        String nameLower;
        String sub;
        boolean dir;
        long size;
        long modified;
        int iconRes;
        int tint;
        int iconBg;
        // Solo modo privilegiado
        boolean link;
        boolean special;
        String perms;
        String owner;
        String safId; // documentId si viene de SAF
    }

    private static class ZipItem {
        String path;
        String name;
        String nameLower;
        String sub;
        boolean dir;
        long size;
        long compressed;
        int count;
        int iconRes;
        int tint;
        int iconBg;

        ZipItem copy() {
            ZipItem c = new ZipItem();
            c.path = path;
            c.name = name;
            c.nameLower = nameLower;
            c.sub = sub;
            c.dir = dir;
            c.size = size;
            c.compressed = compressed;
            c.count = count;
            c.iconRes = iconRes;
            c.tint = tint;
            c.iconBg = iconBg;
            return c;
        }
    }

    // ---------- Lista con reciclaje real ----------
    private class Holder {
        LinearLayout row;
        FrameLayout iconBox;
        GradientDrawable iconBgDrawable;
        ImageView icon;
        TextView check;
        TextView name;
        TextView sub;
        TextView more;
        int position;
        int boundIconRes;
        int boundTint;
        int boundBg;
    }

    private class FileAdapter extends BaseAdapter {
        @Override public int getCount() {
            return zipMode ? shownZip.size() : shownEntries.size();
        }
        @Override public Object getItem(int position) {
            return zipMode ? shownZip.get(position) : shownEntries.get(position);
        }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Holder h;
            if (convertView == null) {
                h = new Holder();
                h.row = new LinearLayout(MainActivity.this);
                h.row.setOrientation(LinearLayout.HORIZONTAL);
                h.row.setGravity(Gravity.CENTER_VERTICAL);
                h.row.setMinimumHeight(dp(72));
                h.row.setPadding(dp(16), dp(8), dp(8), dp(8));

                // Icono grande en cuadrado redondeado; tocarlo selecciona.
                h.iconBox = new FrameLayout(MainActivity.this);
                h.iconBgDrawable = rounded(CARD, 14);
                h.iconBox.setBackground(h.iconBgDrawable);
                h.icon = new ImageView(MainActivity.this);
                FrameLayout.LayoutParams iconLp =
                        new FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER);
                h.iconBox.addView(h.icon, iconLp);
                h.check = makeText("✓", 12, Color.WHITE, true);
                h.check.setGravity(Gravity.CENTER);
                GradientDrawable checkBg = new GradientDrawable();
                checkBg.setShape(GradientDrawable.OVAL);
                checkBg.setColor(ACCENT);
                h.check.setBackground(checkBg);
                FrameLayout.LayoutParams checkLp =
                        new FrameLayout.LayoutParams(dp(20), dp(20),
                                Gravity.BOTTOM | Gravity.END);
                h.iconBox.addView(h.check, checkLp);
                h.iconBox.setOnClickListener(v -> {
                    if (zipMode) {
                        onRowClick(h.position);
                    } else if (h.position < shownEntries.size()) {
                        toggleSelected(shownEntries.get(h.position));
                    }
                });
                h.iconBox.setOnLongClickListener(v -> {
                    onRowLongClick(h.position);
                    return true;
                });
                h.row.addView(h.iconBox, new LinearLayout.LayoutParams(dp(52), dp(52)));

                LinearLayout texts = new LinearLayout(MainActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                texts.setPadding(dp(14), 0, dp(8), 0);
                h.name = makeText("", 16, TEXT, false);
                h.name.setSingleLine(true);
                h.name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                h.sub = makeText("", 13, MUTED, false);
                h.sub.setSingleLine(true);
                h.sub.setEllipsize(TextUtils.TruncateAt.END);
                h.sub.setPadding(0, dp(3), 0, 0);
                texts.addView(h.name);
                texts.addView(h.sub);
                h.row.addView(texts, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1));

                h.more = makeText("⋮", 20, MUTED, false);
                h.more.setGravity(Gravity.CENTER);
                h.more.setMinimumWidth(dp(48));
                h.more.setMinimumHeight(dp(48));
                h.more.setOnClickListener(v -> {
                    if (zipMode && h.position < shownZip.size()) {
                        showZipItemMenu(shownZip.get(h.position));
                    } else if (rootMode && h.position < shownEntries.size()) {
                        showRootItemMenu(shownEntries.get(h.position));
                    } else if (h.position < shownEntries.size()) {
                        showItemMenu(shownEntries.get(h.position));
                    }
                });
                h.row.addView(h.more);
                h.row.setTag(h);
            } else {
                h = (Holder) convertView.getTag();
            }
            h.position = position;

            String name;
            String sub;
            int iconRes;
            int tint;
            int iconBg;
            boolean isSelected = false;
            if (zipMode) {
                ZipItem item = shownZip.get(position);
                name = item.name;
                sub = item.sub;
                iconRes = item.iconRes;
                tint = item.tint;
                iconBg = item.iconBg;
                h.more.setVisibility(View.VISIBLE);
            } else {
                Entry e = shownEntries.get(position);
                name = e.name;
                sub = e.sub;
                iconRes = e.iconRes;
                tint = e.tint;
                iconBg = e.iconBg;
                isSelected = selected.contains(entryKey(e));
                h.more.setVisibility(View.VISIBLE);
            }
            h.row.setBackgroundColor(isSelected ? SELECTED_BG : Color.TRANSPARENT);
            h.check.setVisibility(isSelected ? View.VISIBLE : View.GONE);
            h.name.setText(name);
            h.sub.setText(sub);
            Entry entry = zipMode ? null : shownEntries.get(position);
            Bitmap thumb = null;
            String key = null;
            if (entry != null && wantsThumb(entry)) {
                key = thumbKey(entry);
                thumb = thumbCache.get(key);
            }
            h.iconBox.setTag(key);
            if (thumb != null) {
                applyThumb(h, thumb);
            } else {
                FrameLayout.LayoutParams lp =
                        (FrameLayout.LayoutParams) h.icon.getLayoutParams();
                if (lp.width != dp(28)) {
                    lp.width = dp(28); lp.height = dp(28);
                    h.icon.setLayoutParams(lp);
                }
                h.icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
                if (h.boundIconRes != iconRes) {
                    h.icon.setImageResource(iconRes);
                    h.boundIconRes = iconRes;
                }
                h.icon.setColorFilter(tint);
                h.boundTint = tint;
                if (key != null) loadThumb(entry, h, key);
            }
            if (h.boundBg != iconBg) {
                h.iconBgDrawable.setColor(iconBg);
                h.boundBg = iconBg;
            }
            return h.row;
        }
    }
}
