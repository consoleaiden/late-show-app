package com.lateshow.app.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Outline;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewTreeObserver;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.constraintlayout.motion.widget.MotionLayout;
import androidx.constraintlayout.widget.ConstraintSet;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.fragment.app.Fragment;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.lateshow.app.MainActivity;
import com.lateshow.app.R;
import com.lateshow.app.adapter.VideoAdapter;
import com.lateshow.app.api.VodSyncApi;
import com.lateshow.app.model.CardItem;
import com.lateshow.app.model.Models;
import com.lateshow.app.store.PrefStore;
import com.lateshow.app.util.GestureSeek;
import com.lateshow.app.util.HeroMotionLayout;
import com.lateshow.app.util.OfflineMedia;
import com.lateshow.app.util.TimeUtil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 详情页（单 Activity + Fragment 架构）。
 *
 * <p>为什么是 Fragment：小米相册那种「手指拖着页面缩小、松手回弹/关闭」的跟手感，
 * 必须让详情页和视频列表在同一个窗口里 —— 列表要被真实地"露出来"，而不是靠截图假装。
 * 所以详情页从独立 Activity 改成挂在 {@link MainActivity#openDetail} 上的全屏 Fragment。
 *
 * <p>一镜到底由 {@link HeroMotionLayout}（MotionLayout）承载：
 * progress 0 = 整页展开，1 = 缩到列表卡片位置。进入动画、跟手拖动、松手回弹、
 * 关闭回落全部只是「谁在推这个 progress」，视觉表现完全一致，不会出现两套动画打架。
 * 卡片的屏幕坐标随列表滚动变化，因此 ds_closed 状态在运行时用 ConstraintSet 覆盖
 * （见 {@link #buildClosedState()}）。
 *
 * <p>配色分两段（见 colors.xml 的 heroBand 注释）：信息带（海报 + 片名 / 分类 / 演员 / 标签）
 * 固定用偏深底色 {@code heroBand}，海报底部的渐变才有落点；信息带以下（简介 / 选集 / 推荐）
 * 用主题页底 {@code ink900}（与设置页同色）和主题文字色，随明暗主题切换。
 */
public class DetailFragment extends Fragment
        implements com.lateshow.app.MainActivity.ThemeAware {

    public static final String TAG = "detail";

    private static final String ARG_SLUG = "slug";
    private static final String ARG_VOD_ID = "vodId";
    private static final String ARG_TITLE = "title";
    private static final String ARG_PIC = "pic";
    private static final String ARG_REMARK = "remark";
    private static final String ARG_SOURCE_NAME = "sourceName";
    private static final String ARG_CARD = "cardBounds";   // [x, y, w, h] 屏幕坐标

    /** 配置变更重建时保存播放态（审计 A-12）：线路 / 选集 / 分页 / 内嵌播放位置 */
    private static final String STATE_LINE = "state_line";
    private static final String STATE_EP = "state_ep";
    private static final String STATE_EP_PAGE = "state_ep_page";
    private static final String STATE_INLINE = "state_inline";
    private static final String STATE_SEEK = "state_seek_ms";

    /** 进入：卡片 → 整页 */
    private static final int ENTER_MS = 430;
    /** 松手后自动关闭 */
    private static final int CLOSE_MS = 260;
    /** 松手回弹归位 */
    private static final int SPRING_BACK_MS = 320;
    /** 拖过这个比例（或向下甩得够快）就关闭 */
    private static final float CLOSE_THRESHOLD = 0.3f;
    private static final float FLING_VELOCITY = 900f;
    /** 收起到底时页面的圆角，对齐列表卡片封面 */
    private static final int CARD_RADIUS_DP = 8;

    /** 兜底解析网页播放页用（只在 ExoPlayer 报错时触发一次，不进主流程） */
    private static final String UA_MOBILE =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";
    private static final java.util.regex.Pattern M3U8_PATTERN =
            java.util.regex.Pattern.compile("https?://[^\"'\\s<>\\\\]+\\.m3u8[^\"'\\s<>\\\\]*");
    private static final okhttp3.OkHttpClient pageHttp = new okhttp3.OkHttpClient.Builder()
            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .build();

    private String slug, sourceName, title, pic, remark;
    private long vodId;
    private Models.VideoDetail detail;
    private int curLine = 0, curEp = 0;
    /** true = 详情来自本地缓存（服务器不可达），此时界面标注「离线」 */
    private boolean offlineMode = false;
    /** 详情/分集加载态：骨架 + 呼吸动画 + 失败重试 */
    private View loadingLayer, loadingSpinner, loadingSkeleton, btnRetry;
    /** 方寸品牌加载动画（挂在 loadingSpinner 上，见 onViewCreated） */
    private com.lateshow.app.util.FangcunLoadingDrawable brandLoading;
    private TextView loadingText;
    private android.animation.ObjectAnimator skeletonAnim;
    private final Handler loadHandler = new Handler(Looper.getMainLooper());
    private Runnable showLoadingTask;
    private boolean detailShown = false;

    /** 重建恢复用：renderDetail 完成后恢复播放态，且不会自动出声 */
    private boolean restoringState = false;
    private boolean pendingRestoreInline = false;
    private boolean restorePaused = false;
    private long restoreSeekMs = 0;
    private int restoreLine = 0, restoreEp = 0, restoreEpPage = 0;

    private HeroMotionLayout motion;
    private View scrim, surface, playRoot, topScrim, statusScrim, heroFade;
    /** 整页底色（信息带以下，与主题页底同色）：收起时淡到全透明，只留海报落到卡片上 */
    private ColorDrawable pageBg;
    /** 信息带底色（海报 + 信息模块）：同样在收起时淡出，否则会留一块比卡片大的灰板 */
    private ColorDrawable bandBg;
    /** 信息模块自己的底色：海报态/播放态恒为 heroBand 深色（2026-11-18 起不再随播放态切换） */
    private ColorDrawable infoBg;
    /** 播放态状态栏恢复用：进入播放前记下颜色（方案 bgStart / 引擎关闭透明），退出时还原 */
    private boolean statusBarSaved;
    private int savedStatusBarColor, savedNavBarColor;
    /** 海报态状态栏透明化：进详情前记下 MainActivity 的方案色，详情销毁时还原（多层详情各自记录） */
    private boolean posterBarOverridden;
    private int attachSavedStatusBarColor;
    /** 源站 / 更新信息两颗胶囊的底色（代码绘制，随播放态一起过渡；原 XML ripple 仅按压反馈，胶囊不可点） */
    private GradientDrawable chipBgSource, chipBgUpdate;
    /** 信息带配色过渡（0 海报态 → 1 播放态），与海报区高度动画同参同步 */
    private ValueAnimator bandAnim;
    private float bandTint;
    private final android.animation.ArgbEvaluator argb = new android.animation.ArgbEvaluator();
    private View heroBand;
    private FrameLayout heroWrap;
    private ImageView cover;
    private View btnPlayCover;
    private LinearLayout infoModule, contentCol, tagRow, epPagerRow;
    private android.widget.HorizontalScrollView epPagerScroll;
    private android.widget.ScrollView scrollPlay;

    /** 选集分页：长剧一次铺 700+ 格会让整页测量卡死，按页切换（见 epPagerRow） */
    private int epPage = 0;
    private int epPageSize = 50;
    private int epSpan = 5;
    /** 内嵌播放中：收起不再走淡出，而是播放器淡出、露出海报后照常形变 */
    private boolean inlineActive = false;
    /** 上次看到的集数（只用来把历史里看过的集数画成弱色，避免每次 bind 都读一遍 SharedPreferences） */
    private int historyEp = -1;
    private String curRawUrl;      // 原始地址（可能是网页播放页）
    private String curPlayUrl;     // 归一化后真正在播的直链
    private long curStartMs;
    private boolean triedHtmlResolve;
    /** 进场动画结束后回调（详情页内跳详情时，宿主靠它摘掉下面的旧页） */
    private Runnable enterEndAction;
    private int[] cardBounds;
    private boolean closing = false;      // 收起过程（决定末端是否整页淡出）
    private boolean dismissed = false;
    /** 被更深层详情页盖住时是否正在播放：返回到本页时恢复播放 */
    private boolean resumeOnUncover = false;
    private ValueAnimator motionAnim;
    private float radiusPx = 0f;
    /** 顶部遮罩的两段基础 alpha（由滚动位置决定，0~1）；收起时再乘整体透明度 */
    private float scrimTopBase = 1f, scrimStatusBase = 0f, lastBgAlpha = 1f;
    /** 内容区强制重排的去抖任务（见 scheduleContentTraversal） */
    private Runnable contentTraversalTask;

    private TextView tvTitle, tvMeta, tvDesc, btnToggleDesc, btnPlay, epCount,
            chipSource, chipUpdate, tvActor;
    private View rowActor, rowTags;
    /** 标签胶囊的程序化底：随播放态一起改色，避免浅底上压一块深色（见 applyTagChipTint） */
    private final List<GradientDrawable> tagChipBg = new ArrayList<>();
    private ImageView btnFav;
    /** 一键推送到电视（播放/收藏之间的投屏按钮） */
    private ImageView btnPush;
    /** 点击推送时还没起播：置位后由 playUrl() 在地址确定后补推一次 */
    private boolean pushAfterStart = false;
    private RecyclerView lines;
    /** 选集网格：普通 LinearLayout 按行手动铺（一页 32~40 格，见 renderEpisodes 注释） */
    private LinearLayout epGrid;
    /** 海报区原始高度（屏幕一半）：内嵌播放时收成 16:9，收起/退出播放时恢复 */
    private int posterH;

    // 相关推荐（VodSync v1.9.0 预计算，直连模式为同分类兜底）
    private View relatedSection;
    private RecyclerView relatedList;
    private TextView tvRelatedHint;
    private static final int RELATED_LIMIT = 12;

    // 相同演员作品（v1.9.1 /api/v1/star/related + v1.9.2 /api/v1/star/works）：
    // 「全部」Tab 用 star/related 的 top50 本地展示；明星 Tab 按需拉完整作品并缓存，
    // 旧服务端（无 works 接口）自动降级为本地 match_stars 过滤
    private View castSection;
    private RecyclerView castTabs, castList;
    private TextView tvCastHint;
    private static final int STAR_LIMIT = 50;    // star/related 一次拉足，「全部」Tab 不再发请求
    private static final int CAST_MAX_TABS = 6;  // 「全部」之外最多 6 个明星 Tab
    private Models.StarRelatedResp starResp;
    private String curStarTab;                   // null = 「全部」Tab
    private final Map<String, List<Models.StarCard>> starWorksCache = new HashMap<>();
    private final Map<String, Integer> starTotalCache = new HashMap<>();  // term -> 完整作品总数
    private final Set<String> starWorksLoading = new HashSet<>();
    private int castGen = 0;                     // 防串台：详情切换后丢弃旧请求回调
    private String castHintAll;                  // 「全部」Tab 的提示语（切换 Tab 时恢复用）

    // 内嵌播放器
    private ExoPlayer player;
    private PlayerView playerView;
    private TextView seekOverlay;
    private View playerContainer;
    private String curUrl;
    /** 播放数据源工厂（ UA / Referer 防盗链重试时需要按次更新默认请求头） */
    private DefaultHttpDataSource.Factory httpFactory;
    /** 本次播放是否已带 Referer 重试过：UA 防盗链（真机实测 403）的兜底 */
    private boolean headerRetry;
    /** 画面绑定自愈的重试次数（见 {@link #healSurfaceStep()}） */
    private int surfaceHealTries;
    /** 线路兜底已自动切换的次数（地址 404/403 失效时换线路，见 {@link #tryNextLineFallback()}） */
    private int lineFallbackTries;
    private final Handler saveHandler = new Handler(Looper.getMainLooper());

    /** 全屏播放返回后带回进度，无缝续播内嵌播放 */
    private final ActivityResultLauncher<Intent> fsLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                long pos = result.getData() != null ? result.getData().getLongExtra("pos", 0) : 0;
                if (player != null) {
                    if (pos > 0) player.seekTo(pos);
                    player.play();
                }
            });

    // ==================== 构造 / 生命周期 ====================

    public static DetailFragment newInstance(CardItem item, int[] cardBounds) {
        DetailFragment f = new DetailFragment();
        Bundle b = new Bundle();
        b.putString(ARG_SLUG, item.slug);
        b.putLong(ARG_VOD_ID, item.vodId);
        b.putString(ARG_TITLE, item.title);
        b.putString(ARG_PIC, item.pic);
        b.putString(ARG_REMARK, item.remark);
        b.putString(ARG_SOURCE_NAME, item.sourceName);
        if (cardBounds != null && cardBounds.length == 4) b.putIntArray(ARG_CARD, cardBounds);
        f.setArguments(b);
        return f;
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_detail, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle st) {
        Bundle a = getArguments();
        if (a != null) {
            slug = a.getString(ARG_SLUG);
            vodId = a.getLong(ARG_VOD_ID, -1);
            title = a.getString(ARG_TITLE);
            pic = a.getString(ARG_PIC);
            remark = a.getString(ARG_REMARK);
            sourceName = a.getString(ARG_SOURCE_NAME);
            cardBounds = a.getIntArray(ARG_CARD);
        }
        // 审计 A-12：配置变更（切主题 / 旋转 / 分屏）重建后恢复线路、选集与播放位置
        if (st != null) {
            restoringState = true;
            restoreLine = st.getInt(STATE_LINE, 0);
            restoreEp = st.getInt(STATE_EP, 0);
            restoreEpPage = st.getInt(STATE_EP_PAGE, 0);
            restoreSeekMs = st.getLong(STATE_SEEK, 0);
            pendingRestoreInline = st.getBoolean(STATE_INLINE, false);
        }

        motion = v.findViewById(R.id.motionRoot);
        scrim = v.findViewById(R.id.scrim);
        surface = v.findViewById(R.id.detailSurface);
        playRoot = v.findViewById(R.id.playRoot);
        topScrim = v.findViewById(R.id.topScrim);
        statusScrim = v.findViewById(R.id.statusScrim);
        heroFade = v.findViewById(R.id.heroFade);
        scrollPlay = v.findViewById(R.id.scrollPlay);
        heroBand = v.findViewById(R.id.heroBand);
        heroWrap = v.findViewById(R.id.heroWrap);
        cover = v.findViewById(R.id.cover);
        btnPlayCover = v.findViewById(R.id.btnPlayCover);
        // 播放按钮默认隐藏：详情/分集数据加载成功（hideLoading）后才出现，
        // 加载失败或加载中不给可点的播放入口
        btnPlayCover.setVisibility(View.GONE);
        infoModule = v.findViewById(R.id.infoModule);
        contentCol = v.findViewById(R.id.contentCol);
        loadingLayer = v.findViewById(R.id.loadingLayer);
        loadingSpinner = v.findViewById(R.id.loadingSpinner);
        // 方寸品牌加载动画：无背景色，方框色随明暗主题翻转（brandMarkStroke）；可见时 start、
        // 隐藏时 pause（离屏不空转）
        if (loadingSpinner instanceof ImageView) {
            brandLoading = new com.lateshow.app.util.FangcunLoadingDrawable(requireContext());
            if (PrefStore.get().themeEngineOn()) {
                brandLoading.setAccentColor(com.lateshow.app.theme.ThemeEngine.accentOf(requireContext()));
            }
            ((ImageView) loadingSpinner).setImageDrawable(brandLoading);
        }
        loadingText = v.findViewById(R.id.loadingText);
        loadingSkeleton = v.findViewById(R.id.loadingSkeleton);
        btnRetry = v.findViewById(R.id.btnRetry);
        btnRetry.setBackground(accentBtnBg());
        btnRetry.setOnClickListener(x -> retryLoadDetail());
        epPagerScroll = v.findViewById(R.id.epPagerScroll);
        epPagerRow = v.findViewById(R.id.epPagerRow);

        tvTitle = v.findViewById(R.id.tvTitle);
        tvMeta = v.findViewById(R.id.tvMeta);
        tvDesc = v.findViewById(R.id.tvDesc);
        btnToggleDesc = v.findViewById(R.id.btnToggleDesc);
        btnToggleDesc.setTextColor(com.lateshow.app.theme.ThemeEngine.accentTextColor(requireContext()));
        btnPlay = v.findViewById(R.id.btnPlay);
        btnPlay.setBackground(accentBtnBg());
        btnFav = v.findViewById(R.id.btnFav);
        btnPush = v.findViewById(R.id.btnPush);
        // 与收藏按钮未选中态同色，保证两个圆形按钮视觉一致（颜色随主题 t2 走）
        if (btnPush != null) {
            com.lateshow.app.util.Icons.tint(btnPush, getColor(R.color.t2));
        }
        epCount = v.findViewById(R.id.epCount);
        chipSource = v.findViewById(R.id.chipSource);
        // 「源站」胶囊行首圆点：XML 里写死 dot_acc（@color/acc），运行时按方案主色重画
        chipSource.setCompoundDrawablesWithIntrinsicBounds(
                com.lateshow.app.theme.ThemeEngine.accentDotBg(requireContext()),
                null, null, null);
        chipUpdate = v.findViewById(R.id.chipUpdate);
        tvActor = v.findViewById(R.id.tvActor);
        rowActor = v.findViewById(R.id.rowActor);
        rowTags = v.findViewById(R.id.rowTags);
        tagRow = v.findViewById(R.id.tagRow);
        lines = v.findViewById(R.id.lines);
        epGrid = v.findViewById(R.id.epGrid);
        relatedSection = v.findViewById(R.id.relatedSection);
        relatedList = v.findViewById(R.id.relatedList);
        tvRelatedHint = v.findViewById(R.id.tvRelatedHint);
        castSection = v.findViewById(R.id.castSection);
        castTabs = v.findViewById(R.id.castTabs);
        castList = v.findViewById(R.id.castList);
        tvCastHint = v.findViewById(R.id.tvCastHint);
        playerView = v.findViewById(R.id.playerView);
        seekOverlay = v.findViewById(R.id.seekOverlay);
        playerContainer = v.findViewById(R.id.playerContainer);
        // 排障（真机 2026-11-10 黑屏）：只在「0×0 ↔ 有尺寸」之间变化时记一行，
        // 避免跟随海报高度动画每帧刷日志
        playerContainer.addOnLayoutChangeListener((vv, l, t, r, b, ol, ot, or, ob) -> {
            int w = r - l, h = b - t, ow = or - ol, oh = ob - ot;
            boolean zeroNow = (w == 0 || h == 0);
            boolean zeroBefore = (ow == 0 || oh == 0);
            if (zeroNow != zeroBefore) {
                com.lateshow.app.util.PlayHeaders.diag(
                        "container " + w + "x" + h + " (was " + ow + "x" + oh + ")");
            }
        });

        // 关键改造（真机 2026-11-10 根治「有声无画」）：播放器容器**常驻布局**，靠透明度显隐，
        // 不再用 GONE。真机日志实锤：页面稳定后 GONE→VISIBLE 引发的重排会被上层吞掉
        // （heroWrap 的 lp.height 已改成 713、getHeight() 却一直是 1117，ViewRootImpl 没收到
        // 脏标记），容器永远量不出尺寸 → 画面纹理绑在 0×0 上 = 有声音没画面。
        // 常驻后尺寸从第一次布局就绪，播放时只切 alpha，完全不依赖任何重排。
        // 悬浮工具与手势同步关掉，触摸事件穿透给下层的海报。
        playerContainer.setVisibility(View.VISIBLE);
        playerContainer.setAlpha(0f);
        playerView.setUseController(false);
        View playerTools = v.findViewById(R.id.playerTools);
        if (playerTools != null) playerTools.setVisibility(View.GONE);
        // 倍速/设置胶囊跟随控制栏显隐：轻点屏幕出现、约 2 秒后随控制栏一起自动隐藏，
        // 与全屏页行为一致（media3 控制栏超时 = setControllerShowTimeoutMs(2000)）。
        // 海报态 setUseController(false) 会回调 GONE，胶囊保持隐藏，正好是我们想要的
        playerView.setControllerVisibilityListener(new androidx.media3.ui.PlayerView.ControllerVisibilityListener() {
            @Override public void onVisibilityChanged(int visibility) {
                View tools = getView() != null ? getView().findViewById(R.id.playerTools) : null;
                if (tools != null) tools.setVisibility(
                        visibility == View.VISIBLE && inlineActive ? View.VISIBLE : View.GONE);
                com.lateshow.app.util.PlayHeaders.diag("inline ctrl vis=" + visibility
                        + " inlineActive=" + inlineActive + " tools=" + (tools != null ? tools.getVisibility() : -1));
            }
        });

        // 静态图标：src 由布局指定，这里只做必要着色
        // 封面播放键在深色圆钮上，固定白色
        com.lateshow.app.util.Icons.tint(v.findViewById(R.id.imgPlayCover), 0xF2FFFFFF);

        // 页面分两段：信息带（固定偏深底）+ 信息带以下（跟随主题的页底）
        bandBg = new ColorDrawable(getColor(R.color.heroBand));
        heroBand.setBackground(bandBg);
        // 信息模块自己拿一块底色（不用 heroBand 的，否则播放态会把状态栏让位条也变成浅色，
        // 白图标压在浅底上就看不见了）。两态之间由 applyBandTint 做颜色过渡。
        infoBg = new ColorDrawable(getColor(R.color.heroBand));
        infoModule.setBackground(infoBg);
        // 胶囊底色改为代码绘制：海报态沿用 heroSurface/heroLine（与 bg_hero_chip 一致），
        // 播放态插值到 chipSurfaceOnInk/chipLineOnInk（浅底上的白卡 + 细描边）。
        // 胶囊没有点击行为，ripple 的按压反馈不会被触发，替换无副作用
        chipBgSource = chipGradient();
        chipBgUpdate = chipGradient();
        chipSource.setBackground(chipBgSource);
        chipUpdate.setBackground(chipBgUpdate);
        applyBandTint(0f);
        // 页面底色（playRoot）：与简介/选集区（contentCol）完全同源 = ink900。
        // 播放态下播放器周围的空隙、信息带以下整块都与内容区一色，不再出现
        // 「方案底色（如葡萄冰茶 #A68DD6）与内容区 #F2F3F6 拼接」的割裂感；
        // 主题方案色仍作用于文字/强调/按钮等（见 onThemeChanged）。
        pageBg = new ColorDrawable(getColor(R.color.ink900));
        playRoot.setBackground(pageBg);

        // 海报区：横向满屏、纵向半屏（屏幕高度的一半）
        posterH = getResources().getDisplayMetrics().heightPixels / 2;
        ViewGroup.LayoutParams hlp = heroWrap.getLayoutParams();
        hlp.height = posterH;
        heroWrap.setLayoutParams(hlp);

        // 画面区尺寸在「初始布局」时一次定死（真机 2026-11-10 反复实测：MotionLayout 会吞掉
        // 页面稳定后的 requestLayout —— lp.height 改了、测量永不执行，所以播放态绝不能再
        // 依赖任何布局变化）：
        //   · 播放器容器 topMargin = 状态栏（播放态让位状态栏；海报态容器不可见，无影响）
        //   · PlayerView 高度 = 宽 9/16（不超过海报区），顶对齐
        // 之后播放/停止只切透明度、平移信息带（渲染属性），画面比例恒正确
        // 旋转时由 onConfigurationChanged 重新调用 applyPlayerGeometry()（MainActivity 已
        // 声明 configChanges，旋转不再重建 Activity，播放不中断）
        applyPlayerGeometry();

        // 海报态系统状态栏透明：本页是边到边，海报本来就该盖到屏幕最上沿，
        // MainActivity 的方案色状态栏会压住海报顶部一条（真机 2026-11-18 用户反馈）。
        // 记录进入前的颜色，详情销毁时还原（多层详情叠加时各自记录，互不影响）。
        android.app.Activity pa = getActivity();
        if (pa != null && pa.getWindow() != null && !posterBarOverridden) {
            attachSavedStatusBarColor = pa.getWindow().getStatusBarColor();
            posterBarOverridden = true;
            pa.getWindow().setStatusBarColor(android.graphics.Color.TRANSPARENT);
        }

        tvTitle.setText(title);
        String srcLabel = sourceName != null && !sourceName.isEmpty() ? sourceName : slug;
        if (srcLabel != null && !srcLabel.isEmpty()) chipSource.setText(srcLabel);
        else chipSource.setVisibility(View.GONE);
        if (remark != null && !remark.trim().isEmpty()) chipUpdate.setText(remark.trim());
        else chipUpdate.setVisibility(View.GONE);
        if (pic != null) {
            com.lateshow.app.util.CoverProxy.load(cover, pic, R.color.heroSurface, R.color.heroSurface);
        }

        applyInsets(v);
        setupMotion(st);
        setupScrollScrim();

        v.findViewById(R.id.btnPlayCover).setOnClickListener(x -> playCurrent(0));
        btnPlay.setOnClickListener(x -> {
            if (player != null) {
                if (player.isPlaying()) player.pause();
                else player.play();
            } else {
                playCurrent(0);
            }
        });
        btnToggleDesc.setOnClickListener(x -> {
            boolean expanded = tvDesc.getMaxLines() == Integer.MAX_VALUE;
            tvDesc.setMaxLines(expanded ? 3 : Integer.MAX_VALUE);
            btnToggleDesc.setText(expanded ? "展开简介" : "收起简介");
            // 文本可选与省略号互斥：收起态=截断+…且长按整段复制；展开态=全文可选择复制
            if (expanded) {
                tvDesc.setTextIsSelectable(false);
                tvDesc.setEllipsize(android.text.TextUtils.TruncateAt.END);
            } else {
                tvDesc.setEllipsize(null);
                tvDesc.setTextIsSelectable(true);
            }
        });
        // 标题长按复制（简介收起时长按复制全文）
        tvTitle.setOnLongClickListener(vv -> {
            copyText("标题", tvTitle.getText().toString());
            return true;
        });
        tvDesc.setOnLongClickListener(vv -> {
            // 展开态（可选中文本）：返回 false 放行系统长按 → 进入选择模式
            if (tvDesc.isTextSelectable()) return false;
            copyText("简介", tvDesc.getText().toString());
            return true;
        });
        btnFav.setOnClickListener(x -> toggleFav());
        if (btnPush != null) btnPush.setOnClickListener(x -> pushToTv());
        syncFavState(false);

        loadDetail();
    }

    /** 状态栏 / 导航栏：内容延伸到系统栏下面，海报才能真正盖住顶部那一栏 */
    private void applyInsets(View root) {
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            androidx.core.graphics.Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.ime());
            // 底部留给导航条/手势条，避免最后一屏内容被遮住
            scrollPlay.setPadding(0, 0, 0, bars.bottom);
            int scrimH = bars.top + dp(84);
            setHeight(topScrim, scrimH);
            setHeight(statusScrim, scrimH);
            return insets;
        });
        ViewCompat.requestApplyInsets(root);
    }

    private static void setHeight(View v, int h) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp != null && lp.height != h) {
            lp.height = h;
            v.setLayoutParams(lp);
        }
    }

    /** 海报滚出状态栏后，把深色遮罩换成底色遮罩，文字不会压着一层灰 */
    private void setupScrollScrim() {
        scrollPlay.setOnScrollChangeListener((v, sx, sy, osx, osy) -> {
            float t = Math.min(1f, sy / (float) Math.max(1, heroWrap.getHeight() * 0.55f));
            scrimTopBase = 1f - t;
            scrimStatusBase = t;
            applyScrimAlpha(lastBgAlpha);
        });
    }

    /**
     * 顶部两层遮罩的 alpha = 滚动决定的基础值 × 收起进度决定的整体透明度。
     *
     * <p>不乘这个整体透明度的话，收起到底时页面只有卡片那么大，128dp 的顶部遮罩
     * 会把整张海报压黑 —— 而列表卡片是原色的，摘下浮层那一下就会"亮一下"。
     */
    private void applyScrimAlpha(float overall) {
        if (topScrim != null) topScrim.setAlpha(scrimTopBase * overall);
        if (statusScrim != null) statusScrim.setAlpha(scrimStatusBase * overall);
    }

    // ==================== 一镜到底（MotionLayout 跟手） ====================

    /**
     * 初始化收起态并播进入动画。
     * 首帧先把整页藏起来（INVISIBLE），等布局完成、算好卡片目标位置后再显示，
     * 否则会先闪一帧「铺满的完整页面」。
     */
    private void setupMotion(Bundle st) {
        surface.setVisibility(View.INVISIBLE);
        surface.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                if (radiusPx <= 0.5f) o.setRect(0, 0, v.getWidth(), v.getHeight());
                else o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radiusPx);
            }
        });
        surface.setClipToOutline(true);
        // 海报区同样按收起进度收圆角：末端四个角与卡片完全一致，撤掉浮层时不会露出方角
        heroWrap.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                if (radiusPx <= 0.5f) o.setRect(0, 0, v.getWidth(), v.getHeight());
                else o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radiusPx);
            }
        });
        heroWrap.setClipToOutline(true);

        motion.setOnDragCallback(new HeroMotionLayout.OnDragCallback() {
            @Override public boolean canDragDown() {
                return scrollPlay.getScrollY() <= 0;
            }
            @Override public void onDragStart() {
                cancelMotionAnim();
                fireEnterEnd();   // 进场被手势打断：旧页的清理不能丢，否则会一直压在下面
                closing = true;
                // 下拉跟手收起开始：让宿主露出下一级页面（跟手过程中看到的是上一级，不是列表）
                notifyCloseStarted();
            }
            @Override public void onDragProgress(float progress) {
                setP(progress);
            }
            @Override public void onRelease(float progress, float vy) {
                if (progress > CLOSE_THRESHOLD || vy > FLING_VELOCITY) {
                    // 确定要收起：这时才收掉播放器、恢复海报高度（形变落点按海报本体算）。
                    // 不能放在 onDragStart —— 半途松手回弹时视频就再也回不来了
                    leaveInline();
                    animateTo(progress, 1f, CLOSE_MS, new AccelerateInterpolator(1.3f),
                            DetailFragment.this::dismiss);
                } else {
                    closing = false;
                    notifyCloseAborted();   // 回弹收场：把露出来的下一级重新盖住
                    animateTo(progress, 0f, SPRING_BACK_MS, new DecelerateInterpolator(1.8f), null);
                }
            }
        });

        final boolean restore = st != null;
        motion.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                motion.getViewTreeObserver().removeOnPreDrawListener(this);
                buildClosedState();
                boolean morph = cardBounds != null && cardBounds.length == 4;
                if (restore || !morph) {
                    // 重建，或没有卡片起点（详情页内跳详情且来源卡片已不存在）：直接以展开态出现
                    setP(0f);
                    fireEnterEnd();
                } else {
                    closing = false;
                    setP(1f);
                    animateTo(1f, 0f, ENTER_MS, new DecelerateInterpolator(1.5f), DetailFragment.this::fireEnterEnd);
                }
                surface.setVisibility(View.VISIBLE);
                return true;
            }
        });
    }

    /** 进场动画结束（含「无转场直接展开」的情况）：宿主用它来摘掉下面那张旧的详情页 */
    public void setOnEnterEnd(Runnable r) {
        this.enterEndAction = r;
    }

    private void fireEnterEnd() {
        Runnable r = enterEndAction;
        enterEndAction = null;
        if (r != null) r.run();
    }

    /**
     * 把 MotionScene 的 ds_closed 状态改写成「列表卡片此刻的位置」。
     *
     * <p>卡片位置只有运行时才知道（列表可能滚过、屏幕尺寸也可能变），所以这里按当前
     * 海报在窗口里的位置反算：整页以自身中心为 pivot 等比缩放到卡片宽度，再平移让
     * 海报中心与卡片中心重合 —— 收起到底时海报正好压在卡片上，撤掉 Fragment 时不会跳。
     */
    private void buildClosedState() {
        int rootW = motion.getWidth(), rootH = motion.getHeight();
        if (rootW <= 0 || rootH <= 0 || cardBounds == null || cardBounds.length != 4) return;

        int[] origin = new int[2];
        motion.getLocationOnScreen(origin);
        float cardW = Math.max(1, cardBounds[2]);
        float cardH = Math.max(1, cardBounds[3]);
        float cardCX = cardBounds[0] - origin[0] + cardW / 2f;
        float cardCY = cardBounds[1] - origin[1] + cardH / 2f;

        int[] cl = new int[2];
        cover.getLocationOnScreen(cl);

        // 缩放按「海报 → 卡片」对齐（宽、高分别算）：
        // 收起到底时海报正好铺满卡片，页面其余部分已经淡到全透明，所以撤掉浮层是像素级衔接，
        // 不会出现「比卡片大一圈的深色板」或者收完再跳一下。
        //
        // 高度用海报区原始高度（posterH）而不是 cover.getHeight()：内嵌播放时海报区被收成
        // 16:9，若按当时的高度算，收起终点会窄一圈；而收起前会先恢复海报高度，两者必须一致。
        float posterW = Math.max(1, cover.getWidth());
        float posterH = Math.max(1, this.posterH > 0 ? this.posterH : cover.getHeight());
        float posterCX = cl[0] - origin[0] + posterW / 2f;
        float posterCY = cl[1] - origin[1] + posterH / 2f;
        float sx = cardW / posterW;
        float sy = cardH / posterH;
        float cx = rootW / 2f, cy = rootH / 2f;
        float tx = cardCX - cx - (posterCX - cx) * sx;
        float ty = cardCY - cy - (posterCY - cy) * sy;

        ConstraintSet closed = new ConstraintSet();
        closed.clone(motion);
        closed.setAlpha(R.id.scrim, 0f);
        closed.setScaleX(R.id.detailSurface, sx);
        closed.setScaleY(R.id.detailSurface, sy);
        closed.setTranslationX(R.id.detailSurface, tx);
        closed.setTranslationY(R.id.detailSurface, ty);
        motion.updateState(R.id.ds_closed, closed);
    }

    /** 统一入口：progress 一变，MotionLayout 的约束插值 + 页面自身的叠加效果一起更新 */
    private void setP(float p) {
        p = Math.max(0f, Math.min(1f, p));
        motion.setProgress(p);
        // 海报下方的内容随收起淡出：只剩海报落到卡片上，文字不会缩成一团糊影
        float contentAlpha = 1f - smooth(0.15f, 0.55f, p);
        infoModule.setAlpha(contentAlpha);
        contentCol.setAlpha(contentAlpha);
        // 加载/失败态还没切到内容时，下拉收起也要一起淡出（否则会留一块不透明的占位板）
        if (loadingLayer != null && !detailShown) loadingLayer.setAlpha(contentAlpha);
        // 整页底色（信息带 + 下方内容区）和海报底部渐变一起淡出（只在下拉收起时）：
        // 露出的就是后面的视频列表，最后只剩海报压在卡片上
        float bgAlpha = 1f - smooth(0.45f, 0.88f, p);
        pageBg.setAlpha(Math.round(255 * bgAlpha));
        bandBg.setAlpha(Math.round(255 * bgAlpha));
        if (infoBg != null) infoBg.setAlpha(Math.round(255 * bgAlpha));
        heroFade.setAlpha(bgAlpha);
        lastBgAlpha = bgAlpha;
        applyScrimAlpha(bgAlpha);
        // 内嵌播放中：收起时让播放器先淡出，露出下面一直在位的海报，
        // 这样落点仍然是海报↔卡片，不会出现「视频缩成一张卡片」的跳变。
        //
        // 只有「确实在收起」时才允许淡出（closing 由拖拽/返回设置）。原先只判断
        // inlineActive，凡是形变进度被抬高的场合（进场动画未收敛、旋转重算、动画被
        // cancel）都会把播放层连同控制条、地址条一起抹成透明 —— 真机表现就是
        // 「画面像海报、点哪都没反应」（2026-11-13）。
        if (inlineActive && playerContainer != null) {
            boolean collapsing = closing && p > 0.5f;
            float vAlpha = collapsing ? (1f - smooth(0.52f, 0.90f, p)) : 1f;
            playerContainer.setAlpha(vAlpha);
            if (vAlpha < 0.99f) {
                com.lateshow.app.util.PlayHeaders.diag("player fade p="
                        + String.format(java.util.Locale.US, "%.3f", p) + " alpha="
                        + String.format(java.util.Locale.US, "%.3f", vAlpha)
                        + " closing=" + closing);
            }
        }
        radiusPx = dp(CARD_RADIUS_DP) * p;
        surface.invalidateOutline();
        heroWrap.invalidateOutline();
    }

    private void animateTo(float from, float to, int dur, android.view.animation.Interpolator ip,
                           @Nullable Runnable end) {
        cancelMotionAnim();
        final ValueAnimator va = ValueAnimator.ofFloat(from, to);
        va.setDuration(dur);
        va.setInterpolator(ip);
        va.addUpdateListener(a -> setP((float) a.getAnimatedValue()));
        if (end != null) {
            va.addListener(new AnimatorListenerAdapter() {
                private boolean cancelled = false;
                @Override public void onAnimationCancel(Animator a) { cancelled = true; }
                @Override public void onAnimationEnd(Animator a) {
                    if (!cancelled) end.run();
                }
            });
        }
        motionAnim = va;
        va.start();
    }

    private void cancelMotionAnim() {
        if (motionAnim != null) {
            motionAnim.cancel();
            motionAnim = null;
            // 动画被打断时 alpha 会停在取消的那一帧，可能已经接近全透明：
            // 播放态下按当前形变进度重新对齐播放器透明度，否则画面与控制条会一直看不见
            if (inlineActive && playerContainer != null && motion != null) {
                float p = Math.max(0f, Math.min(1f, motion.getProgress()));
                playerContainer.setAlpha(1f - smooth(0.52f, 0.90f, p));
            }
        }
    }

    /** 系统返回键 / 侧滑返回：走同一套收起动画 */
    public void requestClose() {
        if (dismissed || motion == null || getView() == null) return;
        closing = true;
        cancelMotionAnim();
        fireEnterEnd();
        notifyCloseStarted();   // 收起形变开始前露出下一级（返回时落到上一级的卡片上）
        leaveInline();   // 播放中返回：视频先变回海报，再走形变
        // 海报已经被滚出屏幕（或没有卡片起点＝详情页内跳详情）：形变终点看不到，改「缩小 + 淡出」收场
        if (cardBounds == null || cardBounds.length != 4
                || scrollPlay.getScrollY() > heroWrap.getHeight()) {
            final View root = getView();
            root.animate().alpha(0f).scaleX(0.96f).scaleY(0.96f)
                    .setDuration(200).withEndAction(this::dismiss).start();
            return;
        }
        animateTo(motion.getProgress(), 1f, CLOSE_MS, new AccelerateInterpolator(1.3f),
                this::dismiss);
    }

    private void dismiss() {
        if (dismissed) return;
        dismissed = true;
        inlineActive = false;
        cancelMotionAnim();
        releasePlayer();
        restorePosterStatusBar();
        if (getActivity() instanceof MainActivity) ((MainActivity) getActivity()).onDetailClosed(this);
        // 视图动画已结束，直接摘掉 Fragment（列表在原位，卡片本来就露着）
        getParentFragmentManager().beginTransaction()
                .remove(this)
                .commitAllowingStateLoss();
    }

    /**
     * 被更深层详情页盖住（宿主 {@link MainActivity} 调用）：
     * 暂停播放器避免两路同时出声；视图由宿主 hide，Fragment 保留在栈里。
     */
    public void onCovered() {
        resumeOnUncover = player != null && player.isPlaying();
        if (player != null) player.pause();
    }

    /** 返回手势出栈一级、本页重新成为栈顶（宿主调用）：恢复被盖住前的播放状态 */
    public void onUncovered() {
        if (resumeOnUncover && player != null && !player.isPlaying()) player.play();
        resumeOnUncover = false;
    }

    private void notifyCloseStarted() {
        if (getActivity() instanceof MainActivity) {
            ((MainActivity) getActivity()).onDetailCloseStarted(this);
        }
    }

    private void notifyCloseAborted() {
        if (getActivity() instanceof MainActivity) {
            ((MainActivity) getActivity()).onDetailCloseAborted(this);
        }
    }

    private static float smooth(float start, float end, float x) {
        float t = (x - start) / (end - start);
        t = Math.max(0f, Math.min(1f, t));
        return t * t * (3f - 2f * t);
    }

    // ==================== 收藏 / 详情 ====================

    private void toggleFav() {
        PrefStore.FavItem f = new PrefStore.FavItem();
        f.slug = slug;
        f.sourceName = sourceName;
        f.vodId = vodId;
        f.title = title;
        f.pic = pic;
        f.remarks = remark;
        f.typeName = detail != null ? detail.typeName : null;
        f.content = detail != null ? detail.vodContent : null;
        f.epCount = epCountOf(detail);
        PrefStore.get().toggleFav(f);
        boolean fav = PrefStore.get().isFav(slug, vodId);
        // 收藏即把完整播放数据（线路 + 每集地址）落盘，离线也能播
        if (fav && detail != null) {
            OfflineMedia.saveDetail(detail);
            PrefStore.get().fillOfflineMeta(slug, vodId,
                    detail.typeName, detail.vodContent, epCountOf(detail), true);
        } else if (!fav && PrefStore.get().getHist(slug, vodId) == null) {
            // 取消收藏且没有播放历史：连带清掉离线播放数据
            OfflineMedia.delete(slug, vodId);
            PrefStore.get().setOfflineCached(slug, vodId, false);
        }
        // 详情尚未加载完就点了收藏：补一次加载，成功后会把播放数据缓存下来
        if (fav && detail == null) loadDetail();
        syncFavState(true);
        toast(fav ? "已加入收藏 · 已缓存可离线播放" : "已取消收藏");
    }

    /** 收藏态：描边心形(未收藏) / 实心心形(已收藏)，animate=true 时给一次弹跳反馈 */
    private void syncFavState(boolean animate) {
        boolean fav = PrefStore.get().isFav(slug, vodId);
        if (btnFav == null) return;
        btnFav.setImageResource(fav ? R.drawable.ic_heart : R.drawable.ic_heart_line);
        com.lateshow.app.util.Icons.tint(btnFav, fav ? accent() : getColor(R.color.t2));
        if (animate) {
            btnFav.animate().cancel();
            btnFav.setScaleX(0.82f);
            btnFav.setScaleY(0.82f);
            btnFav.animate().scaleX(1.12f).scaleY(1.12f).setDuration(150)
                    .withEndAction(() -> btnFav.animate().scaleX(1f).scaleY(1f)
                            .setDuration(180).start())
                    .start();
        }
    }

    // ==================== 详情加载态 ====================

    /**
     * 慢网络才显示加载态：延迟 420ms 是两全 —— 详情接口 P95 通常几百毫秒内回来，
     * 立刻盖骨架会闪一下；同时这个时间也覆盖了「一镜到底」420ms 进场动画，
     * 不会在卡片放大到整页的过程中突然糊一层占位。
     */
    private void scheduleLoading() {
        if (detailShown || loadingLayer == null) return;
        cancelLoadingTask();
        showLoadingTask = () -> {
            showLoadingTask = null;
            showLoading();
        };
        loadHandler.postDelayed(showLoadingTask, 420);
    }

    private void cancelLoadingTask() {
        if (showLoadingTask != null) {
            loadHandler.removeCallbacks(showLoadingTask);
            showLoadingTask = null;
        }
    }

    /** 加载中：海报与信息带保持可见（列表卡片已有数据），只把下方内容区换成骨架 */
    private void showLoading() {
        if (detailShown || loadingLayer == null) return;
        contentCol.setVisibility(View.GONE);
        contentCol.setAlpha(0f);
        loadingLayer.setVisibility(View.VISIBLE);
        loadingLayer.setAlpha(1f);
        loadingSpinner.setVisibility(View.VISIBLE);
        if (brandLoading != null) brandLoading.start();
        loadingText.setText("正在加载影片详情与分集…");
        loadingSkeleton.setVisibility(View.VISIBLE);
        btnRetry.setVisibility(View.GONE);
        startSkeletonAnim();
    }

    /** 成功：骨架淡出、真实内容淡入，两条动画并行 200~240ms，切换不跳 */
    private void hideLoading() {
        cancelLoadingTask();
        stopSkeletonAnim();
        detailShown = true;
        // 详情与分集数据到手：海报上的播放按钮此刻才有意义
        if (btnPlayCover != null) btnPlayCover.setVisibility(View.VISIBLE);
        if (loadingLayer == null) return;
        boolean wasShown = loadingLayer.getVisibility() == View.VISIBLE;
        contentCol.setVisibility(View.VISIBLE);
        if (!wasShown) {
            contentCol.setAlpha(1f);
            loadingLayer.setVisibility(View.GONE);
            return;
        }
        contentCol.animate().cancel();
        contentCol.setAlpha(0f);
        contentCol.animate().alpha(1f).setDuration(240)
                .setInterpolator(new DecelerateInterpolator(1.4f)).start();
        loadingLayer.animate().cancel();
        loadingLayer.animate().alpha(0f).setDuration(200)
                .withEndAction(() -> {
                    if (loadingLayer != null) {
                        loadingLayer.setVisibility(View.GONE);
                        loadingLayer.setAlpha(1f);
                    }
                    if (brandLoading != null) brandLoading.pause();
                }).start();
    }

    /** 失败：同一块区域切成明确文案 + 重新加载按钮（保留重试入口，不只是 toast） */
    private void showLoadError(String msg) {
        cancelLoadingTask();
        stopSkeletonAnim();
        if (btnPlayCover != null) btnPlayCover.setVisibility(View.GONE);
        if (loadingLayer == null) return;
        contentCol.setVisibility(View.GONE);
        loadingLayer.animate().cancel();
        loadingLayer.setVisibility(View.VISIBLE);
        loadingLayer.setAlpha(1f);
        loadingSpinner.setVisibility(View.GONE);
        if (brandLoading != null) brandLoading.pause();
        loadingSkeleton.setVisibility(View.GONE);
        loadingText.setText(msg);
        btnRetry.setVisibility(View.VISIBLE);
    }

    private void retryLoadDetail() {
        showLoading();
        loadDetail();
    }

    private void startSkeletonAnim() {
        stopSkeletonAnim();
        skeletonAnim = android.animation.ObjectAnimator.ofFloat(
                loadingSkeleton, View.ALPHA, 0.35f, 0.9f);
        skeletonAnim.setDuration(760);
        skeletonAnim.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        skeletonAnim.setRepeatMode(android.animation.ValueAnimator.REVERSE);
        skeletonAnim.start();
    }

    private void stopSkeletonAnim() {
        if (skeletonAnim != null) {
            skeletonAnim.cancel();
            skeletonAnim = null;
        }
        if (loadingSkeleton != null) loadingSkeleton.setAlpha(1f);
    }

    private void loadDetail() {
        scheduleLoading();   // 慢网络才显示（延迟 420ms），快网络不闪、进场动画不受影响
        com.lateshow.app.api.Catalogs.get().detail(slug, vodId,
            new VodSyncApi.ApiCb<Models.DetailResp>() {
                @Override public void onOk(Models.DetailResp r) {
                    if (!isAdded()) return;
                    if (r.detail == null) {
                        showLoadError("资源不可用，可返回首页重新选择");
                        toast("资源不可用，可返回首页重新选择");
                        return;
                    }
                    detail = r.detail;
                    offlineMode = false;
                    renderDetail();
                    hideLoading();
                    // 已收藏 / 有播放历史 → 刷新离线播放数据（覆盖旧线路与地址）
                    if (PrefStore.get().isFav(slug, vodId) || PrefStore.get().getHist(slug, vodId) != null) {
                        OfflineMedia.saveDetail(detail);
                        PrefStore.get().fillOfflineMeta(slug, vodId,
                                detail.typeName, detail.vodContent, epCountOf(detail), true);
                    }
                }
                @Override public void onErr(String m) {
                    if (!isAdded()) return;
                    // 网络失败：优先用本地缓存的完整播放数据（收藏 / 历史里保存过的）
                    Models.VideoDetail cached = OfflineMedia.loadDetail(slug, vodId);
                    if (cached != null && cached.vodPlayList != null && !cached.vodPlayList.isEmpty()) {
                        detail = cached;
                        offlineMode = true;
                        renderDetail();
                        hideLoading();
                        toast("离线模式：使用本地缓存的播放数据");
                        return;
                    }
                    if (com.lateshow.app.util.AuthGate.handleApiError(requireActivity(), m,
                            DetailFragment.this::loadDetail)) {
                        showLoadError("需 API Token，请在设置页填写");
                        toast("需 API Token，请在设置页填写");
                        return;
                    }
                    String msg = "详情加载失败：" + m
                            + (PrefStore.get().isFav(slug, vodId) ? "（该片未缓存播放数据）" : "");
                    showLoadError(msg);
                    toast(msg);
                }
            });
    }

    /** 分集数：取各线路中最多的一路（不同线路集数可能不同） */
    private static int epCountOf(Models.VideoDetail d) {
        if (d == null || d.vodPlayList == null) return 0;
        int max = 0;
        for (Models.PlayLine l : d.vodPlayList) {
            if (l != null && l.episodes != null) max = Math.max(max, l.episodes.size());
        }
        return max;
    }

    // ==================== 信息模块 ====================

    /** 信息模块（海报渐变落点下方的一个整体）：源站 / 更新信息 / 片名 / 分类·日期 / 演员 / 标签 */
    private void renderInfoModule() {
        if (detail == null) return;
        tvTitle.setText(detail.vodName != null ? detail.vodName : title);
        if (detail.vodPic != null && !detail.vodPic.isEmpty()) {
            com.lateshow.app.util.CoverProxy.load(cover, detail.vodPic,
                    R.color.heroSurface, R.color.heroSurface);
        }

        // 源站：显示名优先，回落 slug
        String srcLabel = sourceName != null && !sourceName.isEmpty() ? sourceName
                : (detail.sourceName != null && !detail.sourceName.isEmpty() ? detail.sourceName : slug);
        if (srcLabel != null && !srcLabel.isEmpty()) {
            chipSource.setText(srcLabel);
            chipSource.setVisibility(View.VISIBLE);
        } else {
            chipSource.setVisibility(View.GONE);
        }

        // 更新信息：vod_remarks（如「更新至 20 集」/「高清」/「已完结」）
        String upd = detail.vodRemarks != null && !detail.vodRemarks.trim().isEmpty()
                ? detail.vodRemarks.trim() : (remark != null ? remark.trim() : null);
        if (upd != null && !upd.isEmpty()) {
            chipUpdate.setText(upd);
            chipUpdate.setVisibility(View.VISIBLE);
        } else {
            chipUpdate.setVisibility(View.GONE);
        }

        // 分类 · 日期（离线时补标记）
        StringBuilder meta = new StringBuilder();
        if (!TextUtils.isEmpty(detail.typeName)) meta.append(detail.typeName);
        if (!TextUtils.isEmpty(detail.vodTime)) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append(TimeUtil.stamp(detail.vodTime));
        }
        if (offlineMode) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append("离线缓存");
        }
        tvMeta.setText(meta);
        tvMeta.setVisibility(meta.length() > 0 ? View.VISIBLE : View.GONE);

        renderActorTags();
    }

    /** 演员 / 标签：数据源没给就整行隐藏（不占位、不出现空标签） */
    private void renderActorTags() {
        if (detail == null) return;
        setActor(splitNames(detail.vodActor));
        setTags(splitNames(detail.vodTag));
    }

    private void setActor(List<String> actors) {
        if (rowActor == null || tvActor == null) return;
        if (actors == null || actors.isEmpty()) {
            rowActor.setVisibility(View.GONE);
            return;
        }
        tvActor.setText(TextUtils.join(" / ", actors));
        rowActor.setVisibility(View.VISIBLE);
    }

    private void setTags(List<String> tags) {
        if (tagRow == null || rowTags == null) return;
        tagRow.removeAllViews();
        tagChipBg.clear();
        if (tags == null || tags.isEmpty()) {
            rowTags.setVisibility(View.GONE);
            return;
        }
        int padH = dp(9), padV = dp(4);
        for (String t : tags) {
            TextView chip = new TextView(requireContext());
            chip.setText(t);
            chip.setTextSize(11f);
            // 胶囊底改成程序化 Drawable：原 bg_hero_tag 固定深色，播放态信息带变浅后
            // 会留下一块突兀的深色块（文字还被刷成深色），这里让它跟「源站/更新」胶囊同款过渡。
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setCornerRadius(dp(6));
            bg.setColor(getColor(R.color.heroSurface));
            bg.setStroke(dp(1), getColor(R.color.heroLine));
            tagChipBg.add(bg);
            chip.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(getColor(R.color.ripple)), bg, null));
            chip.setPadding(padH, padV, padH, padV);
            chip.setMaxLines(1);
            chip.setClickable(true);
            chip.setFocusable(true);
            // 点标签＝用标签值在「当前影片所在源站」检索，复用首页的搜索结构
            final String word = t;
            chip.setOnClickListener(x -> searchTag(word));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(6);
            tagRow.addView(chip, lp);
        }
        rowTags.setVisibility(View.VISIBLE);
        applyTagChipTint(bandTint);
    }

    /**
     * 标签快捷搜索：把标签值交给宿主 Activity，由它收起详情页并切回首页。
     * 源站用「本片所在的源站」，而不是用户当前在首页选中的源站——
     * 否则从收藏/相关推荐跨站跳进来的影片，点标签会搜错站。
     */
    private void searchTag(String word) {
        if (word == null || word.trim().isEmpty()) return;
        if (!(getActivity() instanceof MainActivity)) return;
        String name = sourceName != null && !sourceName.isEmpty() ? sourceName
                : (detail != null && detail.sourceName != null && !detail.sourceName.isEmpty()
                    ? detail.sourceName : slug);
        ((MainActivity) getActivity()).searchFromTag(word.trim(), slug, name);
    }

    /** 标签胶囊配色：海报态深色卡面（与源站胶囊一致）→ 播放态白卡面 + 橙色字（提示可点） */
    private void applyTagChipTint(float t) {
        int solid = colorLerp(t, R.color.heroSurface, R.color.chipSurfaceOnInk);
        int stroke = colorLerp(t, R.color.heroLine, R.color.chipLineOnInk);
        int ink = colorLerpTo(t, R.color.heroT2,
                com.lateshow.app.theme.ThemeEngine.accentTextColor(requireContext()));
        for (GradientDrawable g : tagChipBg) {
            g.setColor(solid);
            g.setStroke(dp(1), stroke);
        }
        if (tagRow != null) {
            for (int i = 0; i < tagRow.getChildCount(); i++) {
                View c = tagRow.getChildAt(i);
                if (c instanceof TextView) ((TextView) c).setTextColor(ink);
            }
        }
    }

    /**
     * 演员 / 标签分词：去空、去重、最多 12 个（防超长撑爆模块）。
     *
     * <p>真实数据里三种写法都有：逗号分隔（"金智媛,李姃垠,孙贤周"）、空格分隔
     * （"井柏然 孙艺洲 张颂文"）、标签用间隔号分组（"中国·2026·悬疑"）。
     * 空格只在「该段全是中文名」时才拆 —— 西文名（"Tom Hanks"）本身带空格，不能拆。
     */
    private static List<String> splitNames(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        for (String part : raw.split("[,，、/|;；·\n]")) {
            String v = part.trim();
            if (v.isEmpty()) continue;
            if (v.indexOf(' ') > 0 && hasCjk(v)) {
                for (String sub : v.split("\\s+")) addName(out, sub.trim());
            } else {
                addName(out, v);
            }
            if (out.size() >= 12) break;
        }
        return out;
    }

    private static void addName(List<String> out, String v) {
        if (v.isEmpty() || out.size() >= 12 || out.contains(v)) return;
        out.add(v);
    }

    private static boolean hasCjk(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;
        }
        return false;
    }

    // ==================== 详情渲染 ====================

    private void renderDetail() {
        renderInfoModule();

        String desc = detail.vodContent;
        if (desc != null) {
            // 先删标签再解码 HTML 实体：数据源简介里常见 &nbsp; &amp; &#39; 等，直接用会显示成字面量
            desc = desc.replaceAll("<[^>]+>", "");
            desc = android.text.Html.fromHtml(desc, android.text.Html.FROM_HTML_MODE_LEGACY).toString();
            // 实体解码后会产生连续空白/不换行空格，压成单个空格
            desc = desc.replaceAll("[\\s\\u00A0]{2,}", " ").trim();
        }
        if (desc == null || desc.isEmpty()) desc = "暂无简介";
        tvDesc.setText(desc);

        // 断点续播：读取历史（线路 + 集数都要恢复；只恢复集数会在多线路时对不上集）
        PrefStore.HistItem h = PrefStore.get().getHist(slug, vodId);
        if (h != null) {
            historyEp = h.epIndex;
            curLine = resolveLineFromHistory(h);
            if (h.epIndex > 0) curEp = h.epIndex;
        }
        if (curLine >= playList().size()) curLine = 0;
        // 审计 A-29：历史里记的线路若已被后端标记不可播，自动切到第一条可播线路
        if (!playList().isEmpty() && curLine < playList().size()
                && !playList().get(curLine).isPlayable()) {
            for (int i = 0; i < playList().size(); i++) {
                Models.PlayLine pl = playList().get(i);
                if (pl != null && pl.isPlayable()) { curLine = i; break; }
            }
        }
        epPage = Math.max(0, curEp / Math.max(1, epPageSize));

        // 审计 A-12：重建恢复优先于历史记录，避免刚选的线路/集数被旧历史覆盖
        if (restoringState) {
            restoringState = false;
            curLine = restoreLine;
            curEp = restoreEp;
            epPage = restoreEpPage;
            if (curLine >= playList().size()) curLine = 0;
            List<Models.Episode> eps = currentEpisodes();
            if (curEp >= eps.size()) curEp = Math.max(0, eps.size() - 1);
        }

        renderLines();
        renderEpisodes();

        if ((h != null && h.playedSec > 0) || restoreSeekMs > 0) {
            btnPlay.setText("继续播放 · " + epName(curEp));
        }

        loadRelated();
        loadCast();

        // 重建后恢复内嵌播放器画面与位置，但保持暂停，不突然出声（A-12）
        if (pendingRestoreInline) {
            pendingRestoreInline = false;
            final long seek = restoreSeekMs;
            restoreSeekMs = 0;
            restorePaused = true;
            View root = getView();
            if (root != null) root.post(() -> {
                if (isAdded() && detail != null) playCurrent(seek);
            });
        }
    }

    /**
     * 断点续播恢复线路。
     *
     * <p>VodSync v1.11.0 会剔除分享页线路并按直链优先重排，线路数组下标不再稳定，
     * 历史里改存稳定标识 original_index，这里按它回查当前位置。查不到说明用户上次选的
     * 那条线路已被服务端剔除，回到第一条（现在的可播线路）；升级前的老历史没有该字段，
     * 回退到旧的数组下标并做边界检查。
     */
    private int resolveLineFromHistory(PrefStore.HistItem h) {
        List<Models.PlayLine> ls = playList();
        if (ls.isEmpty()) return 0;
        if (h != null && h.lineKey != null && h.lineKey >= 0) {
            for (int i = 0; i < ls.size(); i++) {
                Models.PlayLine l = ls.get(i);
                if (l != null && l.stableKey(i) == h.lineKey) return i;
            }
            return 0;
        }
        int legacy = h != null ? h.lineIndex : 0;
        return legacy >= 0 && legacy < ls.size() ? legacy : 0;
    }

    /** 当前线路的稳定标识（写历史 / 传全屏播放器时用）；-1 表示当前无线路 */
    private int lineStableKey(int position) {
        List<Models.PlayLine> ls = playList();
        if (position < 0 || position >= ls.size()) return -1;
        Models.PlayLine l = ls.get(position);
        return l == null ? -1 : l.stableKey(position);
    }

    /** 线路选择：多线路才显示；切换线路会把集数归零并重排选集 */
    private void renderLines() {
        final List<Models.PlayLine> ls = playList();
        if (ls.size() <= 1) {
            lines.setVisibility(View.GONE);
            return;
        }
        lines.setVisibility(View.VISIBLE);
        lines.setLayoutManager(new LinearLayoutManager(requireContext(), RecyclerView.HORIZONTAL, false));
        lines.setAdapter(new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup p, int vt) {
                return new RecyclerView.ViewHolder(getLayoutInflater().inflate(R.layout.item_line, p, false)) {};
            }
            @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder vh, int pos) {
                TextView tv = (TextView) vh.itemView;
                Models.PlayLine l = ls.get(pos);
                // A-29：后端 v1.11+ 下发的 playable=false 线路置灰且不可选（字段缺失=可播）
                final boolean playable = l == null || l.isPlayable();
                tv.setText(l != null && l.name != null ? l.name : "线路" + (pos + 1));
                boolean sel = pos == curLine;
                tv.setEnabled(playable);
                tv.setAlpha(playable ? 1f : 0.42f);
                tv.setBackground(episodeBg(sel));
                tv.setTextColor(sel
                        ? com.lateshow.app.theme.ThemeEngine.accentTextColor(requireContext())
                        : getColor(playable ? R.color.t2 : R.color.t3));
                tv.setOnClickListener(v -> {
                    if (!playable) { toast("该线路暂不可播"); return; }
                    if (curLine == pos) return;
                    curLine = pos;
                    curEp = 0;
                    epPage = 0;
                    lineFallbackTries = 0;   // 用户手动换线路：自动兜底计数复位
                    notifyDataSetChanged();
                    renderEpisodes();
                });
            }
            @Override public int getItemCount() { return ls.size(); }
        });
    }

    /**
     * 选集网格（分页）。
     *
     * <p>真实数据里有 700+ 集的长剧：一次性铺开会把整页测量量顶到上千个 View，
     * 滑动和收起都会卡，所以按 {@link #epPageSize} 分页，页内再按最长集名自适应列数
     * （综艺类的「第20261030期」在 5 列里会被截成马赛克，自动降到 3 列）。
     */
    private void renderEpisodes() {
        final List<Models.Episode> eps = currentEpisodes();
        if (!eps.isEmpty()) {
            if (curEp >= eps.size()) curEp = eps.size() - 1;
            if (curEp < 0) curEp = 0;
        }

        // 列数 / 每页条数：先量最长集名，再定列数，页大小 = 列数 × 8 行
        epSpan = chooseSpan(eps);
        int pageSize = Math.max(1, epSpan * 8);
        if (pageSize != epPageSize) {
            epPageSize = pageSize;
            epPage = curEp / epPageSize;
        }
        int totalPages = Math.max(1, (eps.size() + epPageSize - 1) / epPageSize);
        if (epPage >= totalPages) epPage = totalPages - 1;
        if (epPage < 0) epPage = 0;

        final int from = epPage * epPageSize;
        final int to = Math.min(eps.size(), from + epPageSize);
        if (eps.isEmpty()) {
            epCount.setText("暂无选集");
        } else if (eps.size() > epPageSize) {
            epCount.setText("共 " + eps.size() + " 集 · " + (from + 1) + "-" + to);
        } else {
            epCount.setText(eps.size() + " 集");
        }

        buildEpPager(totalPages, eps.size());

        // 手动铺行：一页最多 epSpan × 8 = 32~40 格，没有虚拟化需求；
        // 换 RecyclerView 反而会被 ScrollView 的 UNSPECIFIED 测量截成两行高（实测 296px），
        // 剩下的格子和滑动一起失效。占位 View 保证最后一行的格子宽度与上面一致。
        epGrid.removeAllViews();
        final int cell = dp(38), gap = dp(3);
        for (int rowStart = from; rowStart < to; rowStart += epSpan) {
            LinearLayout row = new LinearLayout(requireContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < epSpan; c++) {
                final int idx = rowStart + c;
                if (idx >= to) {
                    View ph = new View(requireContext());
                    LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(0, cell, 1f);
                    plp.setMargins(gap, gap, gap, gap);
                    ph.setLayoutParams(plp);
                    row.addView(ph);
                    continue;
                }
                TextView tv = (TextView) getLayoutInflater()
                        .inflate(R.layout.item_episode, row, false);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, cell, 1f);
                lp.setMargins(gap, gap, gap, gap);
                tv.setLayoutParams(lp);
                Models.Episode e = eps.get(idx);
                tv.setText(e != null && e.name != null && !e.name.isEmpty()
                        ? e.name : "第 " + (idx + 1) + " 集");
                // A-29：不可播集置灰、不可点；连播与 playCurrent 也会自动跳过
                final boolean playable = e == null || e.isPlayable();
                boolean cur = idx == curEp;
                boolean watched = historyEp > 0 && idx < historyEp;
                tv.setEnabled(playable);
                tv.setAlpha(playable ? 1f : 0.42f);
                tv.setBackground(episodeBg(cur));
                tv.setTextColor(cur
                        ? com.lateshow.app.theme.ThemeEngine.accentTextColor(requireContext())
                        : getColor((!playable || watched) ? R.color.t3 : R.color.t2));
                tv.setOnClickListener(v -> {
                    if (!playable) { toast("该集暂不可播"); return; }
                    curEp = idx;
                    renderEpisodes();
                    if (lines.getAdapter() != null) lines.getAdapter().notifyDataSetChanged();
                    playCurrent(0);
                });
                row.addView(tv);
            }
            epGrid.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        // 关键：动态铺完行后强制一次真正的布局遍历。
        // MotionLayout 会吞掉页面稳定后的 requestLayout（项目已知坑，见 forceTraversal 注释）：
        // 真机 2026-11-14 实测，addView 之后 epGrid 高度恒为 0，行与格子全部停在初始的
        // 0×0/INVISIBLE，contentCol 也停留在「选集还没铺开」时的旧高度 —— 选集与下方推荐
        // 整整一块都不显示。这里绕开所有中间父容器直接对 DecorView 发请求，确保子树被重测。
        scheduleContentTraversal();
        updatePlayLabel();
    }

    /**
     * 内容区动态填充后的强制重排入口（去抖）。
     *
     * <p>{@link #renderEpisodes()}、{@link #renderRelated()} 都在运行时往 contentCol 里加
     * View / 改可见性，而本页根是 MotionLayout：数据回来时页面早已稳定，中途任何
     * requestLayout 都会被吞掉（见 {@link #forceTraversal()} 的真机取证）。加一次去抖的
     * post，把多次连续渲染合并成一次遍历；仍不够时再由 120ms 后的复查补一刀。
     */
    private void scheduleContentTraversal() {
        if (contentTraversalTask != null) return;
        contentTraversalTask = this::kickTraversal;
        View root = getView();
        if (root == null) return;
        root.post(contentTraversalTask);              // 立即排一次
        root.postDelayed(() -> {                     // 首帧不够时（仍在转场中）再补一刀
            if (contentTraversalTask != null) contentTraversalTask.run();
        }, 120);
    }

    private void kickTraversal() {
        contentTraversalTask = null;
        if (!isAdded() || getView() == null) return;
        forceTraversal();
    }

    /** 长剧分页条：每页一个胶囊「1-40 / 41-80 …」，只有一页时整条隐藏 */
    private void buildEpPager(int totalPages, int total) {
        if (epPagerScroll == null || epPagerRow == null) return;
        epPagerRow.removeAllViews();
        if (totalPages <= 1) {
            epPagerScroll.setVisibility(View.GONE);
            return;
        }
        epPagerScroll.setVisibility(View.VISIBLE);
        for (int i = 0; i < totalPages; i++) {
            final int page = i;
            int start = i * epPageSize + 1;
            int end = Math.min(total, (i + 1) * epPageSize);
            TextView tv = new TextView(requireContext());
            tv.setText(start + "-" + end);
            tv.setTextSize(11f);
            tv.setGravity(android.view.Gravity.CENTER);
            tv.setPadding(dp(10), dp(5), dp(10), dp(5));
            boolean sel = i == epPage;
            tv.setBackground(episodeBg(sel));
            tv.setTextColor(sel
                    ? com.lateshow.app.theme.ThemeEngine.accentTextColor(requireContext())
                    : getColor(R.color.t2));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(6);
            tv.setLayoutParams(lp);
            tv.setOnClickListener(v -> {
                if (epPage == page) return;
                epPage = page;
                curEp = page * epPageSize;      // 翻页后把「当前集」带到该页第一集
                renderEpisodes();
            });
            epPagerRow.addView(tv);
        }
    }

    /** 按最长集名挑列数：保证每个格子放得下一个完整集名（不含边距），3~5 列之间钳制 */
    private int chooseSpan(List<Models.Episode> eps) {
        android.graphics.Paint paint = new android.graphics.Paint();
        paint.setTextSize(android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_SP, 12f, getResources().getDisplayMetrics()));
        float max = 0;
        for (Models.Episode e : eps) {
            if (e == null || e.name == null) continue;
            max = Math.max(max, paint.measureText(e.name));
        }
        if (max <= 0) max = paint.measureText("第88集");
        int avail = getResources().getDisplayMetrics().widthPixels - dp(32);  // 内容区左右各 16dp
        float need = max + dp(16);                                           // 格内留白 + 边距
        int span = (int) Math.floor(avail / Math.max(need, (float) dp(52)));
        return Math.max(3, Math.min(5, span));
    }

    /** 相关推荐：详情响应里内嵌了就直接用（NAS 模式零额外请求），否则按数据源能力补拉一次 */
    private void loadRelated() {
        if (relatedSection == null || detail == null) return;
        List<Models.RelatedCard> emb = detail.related;
        if (emb != null && !emb.isEmpty()) {
            renderRelated(emb, detail.relatedFallback);
            return;
        }
        if (offlineMode) { // 离线缓存里没有推荐数据，不占位
            relatedSection.setVisibility(View.GONE);
            return;
        }
        final Models.VideoDetail base = detail;
        com.lateshow.app.api.Catalogs.get().related(base, RELATED_LIMIT,
            new VodSyncApi.ApiCb<Models.RelatedResp>() {
                @Override public void onOk(Models.RelatedResp r) {
                    if (!isAdded() || detail != base) return; // 期间已切到别的片
                    if (r == null || r.list == null || r.list.isEmpty()) return;
                    renderRelated(r.list, r.fallback);
                }
                @Override public void onErr(String m) {
                    // 推荐属增强项：失败静默收起；已切到别的片时不得收起新片的推荐区（防串台）
                    if (!isAdded() || detail != base) return;
                    if (relatedSection != null) relatedSection.setVisibility(View.GONE);
                }
            });
    }

    /**
     * 渲染横向推荐卡：排除自身。
     *
     * <p>VodSync v1.10.0 起相关度算法换了口径（证据先验 + 权重回归 + 演员余弦），
     * score 整体下调且不再是「相似度百分比」（真命中常见 0.2~0.5，兜底恒为 0）。
     * 继续显示成 86% / 69% 会被误读成评分，所以本版起不再展示具体数值；
     * 推荐语义改由区标题（「按类型 · 主演匹配」/「同类热门」）表达。
     */
    private void renderRelated(final List<Models.RelatedCard> raw, boolean fallback) {
        final List<Models.RelatedCard> list = new ArrayList<>();
        for (Models.RelatedCard c : raw) {
            if (c == null || c.vodId <= 0) continue;
            boolean self = c.vodId == vodId && (c.source == null || c.source.equals(slug));
            if (self) continue;
            list.add(c);
        }
        if (list.isEmpty()) {
            relatedSection.setVisibility(View.GONE);
            return;
        }
        tvRelatedHint.setText(fallback ? "同类热门" : "按类型 · 主演匹配");
        relatedSection.setVisibility(View.VISIBLE);
        relatedList.setLayoutManager(new LinearLayoutManager(requireContext(), RecyclerView.HORIZONTAL, false));
        relatedList.setAdapter(new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup p, int vt) {
                return new RecyclerView.ViewHolder(
                        getLayoutInflater().inflate(R.layout.item_related, p, false)) {};
            }
            @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder vh, int pos) {
                Models.RelatedCard c = list.get(pos);
                View v = vh.itemView;
                ImageView cover = v.findViewById(R.id.relCover);
                TextView name = v.findViewById(R.id.relName);
                TextView score = v.findViewById(R.id.relScore);
                com.lateshow.app.util.CoverProxy.load(cover, c.vodPic,
                        R.color.heroSurface, R.color.heroSurface);
                name.setText(c.vodName != null ? c.vodName : "");
                // score 只用于排序，不再换算成百分比展示（见方法注释：v1.10.0 口径变更）
                score.setVisibility(View.GONE);
                v.setOnClickListener(x -> openOther(c.source != null && !c.source.isEmpty() ? c.source : slug,
                        c.vodId, c.vodName, c.vodPic, c.vodRemarks, c.sourceName, cover));
            }
            @Override public int getItemCount() { return list.size(); }
        });
        // 推荐区从 GONE 变 VISIBLE + 新装 adapter，同样会被 MotionLayout 吞掉布局请求，
        // 必须显式补一次强制遍历，否则这一整块停在 0×0（真机 2026-11-14）
        scheduleContentTraversal();
    }

    /** 相同演员作品：NAS 模式调 /api/v1/star/related（走 star_map 索引，毫秒级）。
     *  空数据 / 离线 / 直连模式一律静默隐藏，不占位不影响主流程 */
    private void loadCast() {
        if (castSection == null || detail == null) return;
        if (offlineMode || com.lateshow.app.api.Catalogs.isStatic()) {
            castSection.setVisibility(View.GONE);
            return;
        }
        final Models.VideoDetail base = detail;
        castGen++;                                    // 详情已切换：之前的明星 Tab 请求回调全部作废
        starWorksCache.clear();
        starTotalCache.clear();
        starWorksLoading.clear();
        curStarTab = null;
        final int gen = castGen;
        com.lateshow.app.api.Catalogs.get().starRelated(base, STAR_LIMIT,
            new VodSyncApi.ApiCb<Models.StarRelatedResp>() {
                @Override public void onOk(Models.StarRelatedResp r) {
                    if (!isAdded() || detail != base || gen != castGen) return; // 期间已切到别的片
                    boolean usable = r != null && r.stars != null && !r.stars.isEmpty()
                            && r.list != null && !r.list.isEmpty();
                    starResp = usable ? r : null;
                    curStarTab = null;
                    // 详情没有演员字段时，用 star_map 命中的明星集补进信息模块
                    if (starResp != null && detail != null && TextUtils.isEmpty(detail.vodActor)) {
                        setActor(starResp.stars);
                    }
                    if (starResp == null) {
                        castSection.setVisibility(View.GONE);
                        return;
                    }
                    renderCast();
                }
                @Override public void onErr(String m) {
                    if (castSection != null) castSection.setVisibility(View.GONE);
                }
            });
    }

    /** 渲染明星 Tab（全部 + 命中明星）与横向影片卡。
     *  Tab 排序优先用服务端 star_counts（v1.9.2 完整作品数，可包含被 top50 挤出的明星），
     *  旧服务端自动降级为本地命中数；明星 Tab 切换按需调 star/works 拉完整作品 */
    private void renderCast() {
        // 本地命中数：「全部」Tab 的 top50 列表里各明星出现的次数
        final Map<String, Integer> hitCount = new HashMap<>();
        for (Models.StarCard c : starResp.list) {
            if (c.match_stars == null) continue;
            for (String s : c.match_stars) {
                Integer n = hitCount.get(s);
                hitCount.put(s, n == null ? 1 : n + 1);
            }
        }
        final Map<String, Integer> counts = starResp.starCounts != null
                ? starResp.starCounts : hitCount;     // 新服务端用完整作品数，旧服务端退回本地命中
        final List<String> ranked = new ArrayList<>(starResp.stars);
        java.util.Collections.sort(ranked, (a, b) -> Integer.compare(
                counts.getOrDefault(b, 0), counts.getOrDefault(a, 0)));
        final List<String> tabs = new ArrayList<>();
        tabs.add(null);
        for (String s : ranked) {
            if (tabs.size() > CAST_MAX_TABS) break;
            if (s != null && !s.trim().isEmpty() && !tabs.contains(s)
                    && counts.getOrDefault(s, 0) > 0) tabs.add(s);
        }

        castHintAll = starResp.stars.get(0);
        if (starResp.stars.size() > 1) castHintAll += " 等 " + starResp.stars.size() + " 位";
        if (starResp.truncated) castHintAll += " · 已截取前 " + STAR_LIMIT + " 部";
        tvCastHint.setText(curStarTab == null ? castHintAll : tabHint(curStarTab));

        castTabs.setLayoutManager(new LinearLayoutManager(requireContext(), RecyclerView.HORIZONTAL, false));
        castTabs.setAdapter(new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup p, int vt) {
                return new RecyclerView.ViewHolder(getLayoutInflater()
                        .inflate(R.layout.item_cast_tab, p, false)) {};
            }
            @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder vh, int pos) {
                String t = tabs.get(pos);
                TextView tv = vh.itemView.findViewById(R.id.tabText);
                boolean sel = t == null ? curStarTab == null : t.equals(curStarTab);
                tv.setText(t == null ? "全部" : tabLabel(t));
                tv.setBackground(sel
                        ? com.lateshow.app.theme.ThemeEngine.accentPillBg(requireContext())
                        : ContextCompat.getDrawable(requireContext(), R.drawable.bg_seg_off));
                tv.setTextColor(getColor(sel ? R.color.maskText : R.color.t2));
                vh.itemView.setOnClickListener(x -> {
                    boolean same = t == null ? curStarTab == null : t.equals(curStarTab);
                    if (same) return;
                    curStarTab = t;
                    castTabs.getAdapter().notifyDataSetChanged();
                    castList.getAdapter().notifyDataSetChanged();
                    castList.scrollToPosition(0);
                    updateCastHint();
                    if (t != null && !starWorksCache.containsKey(t)) loadStarWorks(t);
                });
            }
            @Override public int getItemCount() { return tabs.size(); }
        });

        castList.setLayoutManager(new LinearLayoutManager(requireContext(), RecyclerView.HORIZONTAL, false));
        castList.setAdapter(new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup p, int vt) {
                return new RecyclerView.ViewHolder(getLayoutInflater()
                        .inflate(R.layout.item_related, p, false)) {};
            }
            @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder vh, int pos) {
                Models.StarCard c = castFiltered().get(pos);
                View v = vh.itemView;
                ImageView cover = v.findViewById(R.id.relCover);
                TextView name = v.findViewById(R.id.relName);
                TextView tag = v.findViewById(R.id.relScore);
                com.lateshow.app.util.CoverProxy.load(cover, c.vodPic,
                        R.color.heroSurface, R.color.heroSurface);
                name.setText(c.vodName != null ? c.vodName : "");
                // 「全部」Tab 显示共享明星（如「吴京」）；明星 Tab 内已不言自明，隐藏
                if (curStarTab == null && c.match_stars != null && !c.match_stars.isEmpty()) {
                    tag.setText(c.match_stars.get(0));
                    tag.setVisibility(View.VISIBLE);
                } else {
                    tag.setVisibility(View.GONE);
                }
                v.setOnClickListener(x -> openOther(c.source != null && !c.source.isEmpty() ? c.source : slug,
                        c.vodId, c.vodName, c.vodPic, c.vodRemarks, null, cover));
            }
            @Override public int getItemCount() { return castFiltered().size(); }
        });
        castSection.setVisibility(View.VISIBLE);
    }

    /** 当前 Tab 的影片：null=全部（star/related top50 全量展示）；
     *  明星 Tab 优先用 star/works 缓存，未命中（加载中或旧服务端无接口）回退本地 match_stars 过滤 */
    private List<Models.StarCard> castFiltered() {
        List<Models.StarCard> out = new ArrayList<>();
        if (starResp == null || starResp.list == null) return out;
        if (curStarTab == null) {
            for (Models.StarCard c : starResp.list) {
                if (c != null && c.vodId > 0) out.add(c);
            }
            return out;
        }
        List<Models.StarCard> cached = starWorksCache.get(curStarTab);
        if (cached != null) {
            out.addAll(cached);
            return out;
        }
        for (Models.StarCard c : starResp.list) {   // 降级：本地过滤 top50 内命中该明星的影片
            if (c == null || c.vodId <= 0) continue;
            if (c.match_stars == null || !c.match_stars.contains(curStarTab)) continue;
            out.add(c);
        }
        return out;
    }

    /** 明星 Tab 按需拉取该明星完整作品（v1.9.2 /api/v1/star/works），结果缓存；失败静默降级为本地过滤 */
    private void loadStarWorks(String term) {
        final Models.VideoDetail base = detail;
        final int gen = castGen;
        starWorksLoading.add(term);
        com.lateshow.app.api.Catalogs.get().starWorks(base, term, STAR_LIMIT,
            new VodSyncApi.ApiCb<Models.StarWorksResp>() {
                @Override public void onOk(Models.StarWorksResp r) {
                    starWorksLoading.remove(term);
                    if (!isAdded() || detail != base || gen != castGen) return;
                    starWorksCache.put(term, r != null && r.list != null
                            ? r.list : new ArrayList<>());
                    if (r != null && r.total > 0) starTotalCache.put(term, r.total);
                    if (term.equals(curStarTab)) {
                        updateCastHint();
                        if (castList.getAdapter() != null) castList.getAdapter().notifyDataSetChanged();
                        castList.scrollToPosition(0);
                    }
                }
                @Override public void onErr(String m) {
                    starWorksLoading.remove(term);
                    // 旧服务端无 works 接口（404）或网络失败：不缓存，castFiltered 自动回退本地过滤
                    if (!isAdded() || detail != base || gen != castGen) return;
                    if (term.equals(curStarTab)) updateCastHint();
                }
            });
        updateCastHint();   // 立即切换为「加载中」提示
    }

    /** 明星区提示语：「全部」Tab 用汇总语；明星 Tab 显示「共 N 部」/「加载中」 */
    private void updateCastHint() {
        if (tvCastHint == null || starResp == null) return;
        tvCastHint.setText(curStarTab == null ? castHintAll : tabHint(curStarTab));
    }

    private String tabHint(String term) {
        Integer total = starTotalCache.get(term);
        if (total == null && starResp.starCounts != null) total = starResp.starCounts.get(term);
        if (total != null && total > 0) return term + " · 共 " + total + " 部";
        if (starWorksLoading.contains(term)) return term + " · 作品加载中…";
        return term;
    }

    /** Tab 文案：作品数已知时附带角标（如「奈奈·42」），未知只显示名字 */
    private String tabLabel(String term) {
        Integer total = starTotalCache.get(term);
        if (total == null && starResp.starCounts != null) total = starResp.starCounts.get(term);
        return total != null && total > 0 ? term + "·" + total : term;
    }

    /**
     * 统一取播放线路。
     *
     * <p>NAS 详情接口会直接给结构化的 vod_play_list；直连模式和一些旧缓存只有
     * vod_play_url 原始串（"线路$$$线路"，线路内 "集名$地址#集名$地址"）。
     * 这里统一补齐，避免出现「接口有播放地址但选集是空的、点播放没反应」。
     */
    private List<Models.PlayLine> playList() {
        if (detail == null) return new ArrayList<>();
        if (detail.vodPlayList != null && !detail.vodPlayList.isEmpty()) return detail.vodPlayList;
        if (!TextUtils.isEmpty(detail.vodPlayUrl)) {
            detail.vodPlayList = parsePlayUrl(detail.vodPlayUrl);
        }
        return detail.vodPlayList != null ? detail.vodPlayList : new ArrayList<>();
    }

    /**
     * 客户端兜底解析 vod_play_url。
     * 审计 A-32 / D-01：原先与 {@code StaticCatalog.parsePlayList()} 是两份同构实现，
     * 现统一委托 {@link com.lateshow.app.util.PlayListParser}，规则只维护一处。
     */
    private static List<Models.PlayLine> parsePlayUrl(String raw) {
        return com.lateshow.app.util.PlayListParser.parseRaw(raw);
    }

    private List<Models.Episode> currentEpisodes() {
        List<Models.PlayLine> ls = playList();
        if (ls.isEmpty()) return new ArrayList<>();
        if (curLine < 0 || curLine >= ls.size()) curLine = 0;
        Models.PlayLine l = ls.get(curLine);
        if (l == null || l.episodes == null) return new ArrayList<>();
        return l.episodes;
    }

    private String epName(int idx) {
        List<Models.Episode> eps = currentEpisodes();
        if (eps.isEmpty()) return "";
        Models.Episode e = eps.get(Math.min(idx, eps.size() - 1));
        return e.name != null ? e.name : "第 " + (idx + 1) + " 集";
    }

    private void updatePlayLabel() {
        if (btnPlay == null) return;
        List<Models.Episode> eps = currentEpisodes();
        if (eps.isEmpty()) {
            // 没有可播地址时按钮文案要说清楚，别留一个「播放 · 」让人以为点了没反应
            btnPlay.setText("暂无可播放的选集");
            return;
        }
        PrefStore.HistItem h = PrefStore.get().getHist(slug, vodId);
        String prefix;
        if (player != null) {
            prefix = player.isPlaying() ? "暂停 · " : "继续播放 · ";
        } else {
            prefix = (h != null && h.playedSec > 0 && h.epIndex == curEp) ? "继续播放 · " : "播放 · ";
        }
        btnPlay.setText(prefix + epName(curEp));
    }

    // ==================== 播放 ====================

    /** 审计 A-12：配置变更重建前保存播放态，onViewCreated / renderDetail 负责恢复 */
    @Override
    public void onSaveInstanceState(@NonNull Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(STATE_LINE, curLine);
        out.putInt(STATE_EP, curEp);
        out.putInt(STATE_EP_PAGE, epPage);
        out.putBoolean(STATE_INLINE, inlineActive);
        out.putLong(STATE_SEEK, player != null ? player.getCurrentPosition() : 0L);
    }

    @Override
    public void onResume() {
        super.onResume();
        // 详情页整页深色 → 状态栏图标固定白色（离开时由 MainActivity 还原）
        setLightStatusBarIcons(false);
        // 从播放器返回后刷新继续播放标签与选集状态
        if (detail != null && epGrid.getChildCount() > 0) {
            renderEpisodes();
        }
        // 播放偏好开关可能在设置页改过：回到详情页时按当前偏好刷新播放地址工具条
        if (inlineActive && curPlayUrl != null) {
            com.lateshow.app.util.StreamBar.bind(getView(),
                    com.lateshow.app.api.VodSyncApi.get().decorate(curPlayUrl));
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        // 离开页面（含进全屏）时保存进度并暂停内嵌播放
        if (player != null) {
            long d = player.getDuration() > 0 ? player.getDuration() / 1000 : 0;
            saveProgress(player.getCurrentPosition() / 1000, d);
            player.pause();
        }
    }

    @Override
    public void onDestroyView() {
        cancelLoadingTask();
        stopSkeletonAnim();
        if (loadingLayer != null) loadingLayer.animate().cancel();
        if (contentCol != null) contentCol.animate().cancel();
        cancelMotionAnim();
        releasePlayer();
        restorePosterStatusBar();
        super.onDestroyView();
    }

    /** 详情页离场：把进详情前的系统状态栏颜色还给宿主（列表页的方案色 / 上一层详情的透明） */
    private void restorePosterStatusBar() {
        android.app.Activity a = getActivity();
        if (a != null && a.getWindow() != null && posterBarOverridden) {
            posterBarOverridden = false;
            a.getWindow().setStatusBarColor(attachSavedStatusBarColor);
        }
    }

    private void releasePlayer() {
        saveHandler.removeCallbacksAndMessages(null);
        if (player != null) {
            player.release();
            player = null;
        }
    }

    private void setLightStatusBarIcons(boolean light) {
        if (getActivity() == null) return;
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(
                getActivity().getWindow(), getActivity().getWindow().getDecorView());
        c.setAppearanceLightStatusBars(light);
    }

    /**
     * 播放态系统栏：视频画面上下的系统栏底色直接可见。播放中状态栏刷成与信息带
     * 同色的 heroBand 深灰 + 白色图标（2026-11-18 用户要求播放态与海报态同色），
     * 导航栏保持与内容区同源的 ink900，不再露出方案底色（如葡萄冰茶的紫色）；
     * 退出播放恢复进入前的颜色
     * （状态栏方案 bgStart / 引擎关闭透明；导航栏方案色 + navAlpha）与白色图标。
     */
    private void applyPlayingStatusBar(boolean playing) {
        android.app.Activity a = getActivity();
        if (a == null || a.getWindow() == null) return;
        android.view.Window w = a.getWindow();
        if (playing) {
            savedStatusBarColor = w.getStatusBarColor();
            savedNavBarColor = w.getNavigationBarColor();
            statusBarSaved = true;
            // 状态栏与信息带同色（heroBand 深灰）：视频上方的让位条与信息带连成一体；
            // 深底配白色图标。导航栏保持与内容区同源（ink900）。
            w.setStatusBarColor(getColor(R.color.heroBand));
            w.setNavigationBarColor(getColor(R.color.ink900));
            setLightStatusBarIcons(false);
        } else if (statusBarSaved) {
            statusBarSaved = false;
            w.setStatusBarColor(savedStatusBarColor);
            w.setNavigationBarColor(savedNavBarColor);
            setLightStatusBarIcons(false);
        }
    }

    /** 从 from 起找第一条可播且带地址的集；后端 v1.11+ 的 playable=false 直接跳过（A-29） */
    private static int nextPlayable(List<Models.Episode> eps, int from) {
        for (int i = Math.max(0, from); i < eps.size(); i++) {
            Models.Episode e = eps.get(i);
            if (e != null && !TextUtils.isEmpty(e.url) && e.isPlayable()) return i;
        }
        return -1;
    }

    private void playCurrent(long seekMs) {
        List<Models.Episode> eps = currentEpisodes();
        if (eps.isEmpty()) {
            toast("暂无可播放的选集");
            return;
        }
        if (curEp < 0) curEp = 0;
        int target = nextPlayable(eps, curEp);
        if (target < 0) {
            toast("当前线路没有可播选集，试试切换线路");
            return;
        }
        if (target != curEp) {
            curEp = target;
            epPage = curEp / Math.max(1, epPageSize);
            renderEpisodes();
        }
        Models.Episode e = eps.get(curEp);
        if (e == null || TextUtils.isEmpty(e.url)) {
            toast("该集没有播放地址，试试切换线路");
            return;
        }

        PrefStore.HistItem h = PrefStore.get().getHist(slug, vodId);
        long startMs = seekMs;
        if (startMs == 0 && h != null && h.epIndex == curEp) startMs = h.playedSec * 1000;
        // 无历史进度（或换了选集）：应用「跳过片头」设置，从设定秒数开始播放
        if (startMs == 0) {
            int skip = PrefStore.get().skipIntroSec();
            if (skip > 0) startMs = skip * 1000L;
        }
        // 到此为止 startMs 都是**原始时间轴**（历史进度 / 跳过片头秒数）。
        // 去广告会把片头片尾整段删掉，播放器时间轴随之变短：起播前换算一次，
        // 之后 curStartMs / 线路重播 / 内嵌↔全屏传递都统一用过滤后轴，不再二次映射。
        long rawStartMs = startMs;
        // 用 guessStreamUrl 而不是剧集原始地址：有的源站给的是播放页，实际流地址是它的
        // index.m3u8，过滤缓存的 key 跟着真实流走。
        String mapKey = guessStreamUrl(e.url);
        startMs = com.lateshow.app.util.AdFilter.mapStartMs(mapKey, rawStartMs);
        if (startMs != rawStartMs) {
            com.lateshow.app.util.PlayHeaders.diag("resume map raw=" + rawStartMs
                    + " -> " + startMs);
        }

        // 播放即产生历史 → 同时把完整播放数据落盘，保证收藏/历史页离线可播
        if (detail != null) {
            OfflineMedia.saveDetail(detail);
            PrefStore.get().fillOfflineMeta(slug, vodId,
                    detail.typeName, detail.vodContent, epCountOf(detail), true);
        }

        // 先写一条历史占位（播放器内会持续更新进度）；总时长同样先换到过滤后轴，
        // saveProgress 里再统一换回去，避免「原始轴进 → 被二次反向映射」放大数值。
        curPlayUrl = mapKey;   // saveProgress 按它换算，此时还没走 playUrl
        long totalForSave = h != null && h.totalSec > 0
                ? com.lateshow.app.util.AdFilter.mapStartMs(mapKey, h.totalSec * 1000L) / 1000 : 0;
        saveProgress(startMs / 1000, totalForSave);
        lineFallbackTries = 0;   // 用户点播（非自动兜底）：线路兜底计数复位
        startInline(e.url, startMs);
    }

    /** 内嵌播放窗口的高度：横向满屏的 16:9（比「屏幕一半」的海报矮） */
    /** 胶囊底：深色卡面 + 细描边的圆角胶囊，颜色由 applyBandTint 按播放态写入 */
    private GradientDrawable chipGradient() {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(999));   // 与 bg_hero_chip 的 999dp 一致，高度一半即全圆
        g.setColor(getColor(R.color.heroSurface));
        g.setStroke(dp(1), getColor(R.color.heroLine));
        return g;
    }

    /**
     * 信息带配色：t = 0 海报态（固定深色底 + 浅色文字），t = 1 播放态（与内容区同底 + 主题文字）。
     *
     * <p>只改颜色不动布局，所以能和海报区高度动画用同一套时间/插值并行跑：
     * 内容上移的同时信息带整体"融进"下方简介与选集区，标题/分类/时间也跟着换成深色字，
     * 不会出现底色已经变浅、文字还是白字（或反之）的中间帧。
     */
    private void applyBandTint(float t) {
        t = Math.max(0f, Math.min(1f, t));
        bandTint = t;
        // 2026-11-18 起信息带配色不再随播放态切换（播放态与海报态同为 heroBand 深色
        // + 白字，系统状态栏也用 heroBand），bandTint 恒为 0，本方法只做兜底归零；
        // 下面的过渡逻辑保留，便于日后需要恢复两态配色时直接启用。
        int bandOnPage = com.lateshow.app.theme.ThemeEngine.mix(
                getColor(R.color.ink900), 0xFF000000, 0.05f);
        if (infoBg != null) infoBg.setColor(colorLerpTo(t, R.color.heroBand, bandOnPage));
        if (tvTitle != null) tvTitle.setTextColor(colorLerp(t, R.color.heroT1, R.color.t1));
        if (tvMeta != null) tvMeta.setTextColor(colorLerp(t, R.color.heroT3, R.color.t3));
        if (tvActor != null) tvActor.setTextColor(colorLerp(t, R.color.heroT2, R.color.t2));
        // 演员/标签两行的行首小字 + 标签胶囊（多数片源为空、行是 GONE，有数据时一并过渡）
        int label = colorLerp(t, R.color.heroT3, R.color.t3);
        setFirstChildTextColor(rowActor, label);
        setFirstChildTextColor(rowTags, label);
        applyTagChipTint(t);
        // 「源站 / 更新信息」两颗胶囊：底色、描边、文字随播放态一起过渡，
        // 与信息带底色同一条 240ms 曲线，不会出现浅底上还压着深色胶囊的中间帧
        if (chipBgSource != null && chipBgUpdate != null) {
            int solid = colorLerp(t, R.color.heroSurface, R.color.chipSurfaceOnInk);
            int stroke = colorLerp(t, R.color.heroLine, R.color.chipLineOnInk);
            chipBgSource.setColor(solid);   chipBgSource.setStroke(dp(1), stroke);
            chipBgUpdate.setColor(solid);   chipBgUpdate.setStroke(dp(1), stroke);
        }
        if (chipSource != null) chipSource.setTextColor(colorLerp(t, R.color.heroT1, R.color.t1));
        if (chipUpdate != null) chipUpdate.setTextColor(colorLerpTo(t, R.color.heroAccText,
                com.lateshow.app.theme.ThemeEngine.accentTextColor(requireContext())));
    }

    private void setFirstChildTextColor(View row, int color) {
        if (!(row instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) row;
        if (g.getChildCount() == 0) return;
        View c = g.getChildAt(0);
        if (c instanceof TextView) ((TextView) c).setTextColor(color);
    }

    private int colorLerp(float t, int fromRes, int toRes) {
        return (int) argb.evaluate(t, getColor(fromRes), getColor(toRes));
    }

    /**
     * 同上，但 to 直接给运行时算出的 ARGB 颜色值。
     *
     * <p>主题引擎的方案色（Resolved.bgStart 等）是代码里算出来的 int，不是资源 ID；
     * 直接喂给 {@link #colorLerp} 会被 getColor() 当成资源 ID 解析，抛
     * Resources$NotFoundException（表现为进详情页即崩）。
     */
    private int colorLerpTo(float t, int fromRes, int toColor) {
        return (int) argb.evaluate(t, getColor(fromRes), toColor);
    }

    /** 播放态切换：底色/文字色过渡（与内容上弹的 240ms 减速曲线保持一致） */
    private void animateBandTint(float to) {
        if (bandAnim != null) bandAnim.cancel();
        final float from = bandTint;
        bandAnim = ValueAnimator.ofFloat(from, to);
        bandAnim.setDuration(240);
        bandAnim.setInterpolator(new DecelerateInterpolator(1.6f));
        bandAnim.addUpdateListener(a -> applyBandTint((float) a.getAnimatedValue()));
        bandAnim.start();
    }

    /**
     * 状态栏高度（px）。
     *
     * <p>本页是边到边（{@code setDecorFitsSystemWindows(false)}）：海报态要铺到屏幕最上沿，
     * 所以不能给根布局加 padding；只有播放态才把播放器顶部让出这块高度。
     */
    /**
     * 按当前屏幕尺寸重算画面区几何：海报区半屏高、容器让位状态栏、画面 9/16 顶对齐。
     * 初始化与旋转（onConfigurationChanged）共用；旋转时整棵视图树本来就要重新测量，
     * 这里改的 lp 一定会在本次遍历中被执行，不会被 MotionLayout 吞掉。
     */
    private void applyPlayerGeometry() {
        if (heroWrap == null || playerContainer == null || playerView == null) return;
        posterH = getResources().getDisplayMetrics().heightPixels / 2;
        ViewGroup.LayoutParams hlp = heroWrap.getLayoutParams();
        if (hlp != null && hlp.height != posterH) {
            hlp.height = posterH;
            heroWrap.setLayoutParams(hlp);
        }
        int inset = statusBarInsetPx();
        ViewGroup.MarginLayoutParams clp =
                (ViewGroup.MarginLayoutParams) playerContainer.getLayoutParams();
        if (clp != null && clp.topMargin != inset) {
            clp.topMargin = inset;
            playerContainer.setLayoutParams(clp);
        }
        ViewGroup.LayoutParams pvLp = playerView.getLayoutParams();
        int pvH = Math.min(playerHeightPx(), Math.max(dp(1), posterH - inset));
        if (pvLp instanceof androidx.constraintlayout.widget.ConstraintLayout.LayoutParams) {
            androidx.constraintlayout.widget.ConstraintLayout.LayoutParams cl =
                    (androidx.constraintlayout.widget.ConstraintLayout.LayoutParams) pvLp;
            if (cl.height != pvH || cl.verticalBias != 0f) {
                cl.height = pvH;
                cl.verticalBias = 0f;   // 固定高度后不再上下贴满，顶对齐到容器顶
                playerView.setLayoutParams(cl);
            }
        }
    }

    /**
     * 旋转（MainActivity 已声明 orientation configChanges，不再重建）：
     * 重算画面区几何；播放中同步内容上弹位移（注意与 startInline 一致：平移量是 -shift）。
     *
     * <p>真机 2026-11-10（v1.5.129/130）：横→竖后视频下方露黑腔。两个叠加的原因：
     * ① MotionLayout 在旋转重测量时把 translationY 清零（时机不定，单次 post 补不中）；
     * ② v1.5.130 的补偿把符号写反（+shift 把内容往下推）。最终方案：这里按正确符号
     * 立即补一次，再由 shiftGuard 守卫循环兜底（偏了随时拉回）。
     */
    @Override public void onConfigurationChanged(@NonNull android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyPlayerGeometry();
        // 旋转后画面容器尺寸变了，比例必须重新下发：ARFL 会按新尺寸重算，
        // 少了这一步竖屏视频在横屏下会被拉满整条 16:9（真机 2026-11-13）
        applyVideoAspect();
        if (inlineActive) {
            // applyPlayerGeometry 先恢复了海报高度：播放态重新收成「状态栏 + 画面」高
            applyPlayingHeroHeight(true);
            movePlayingBand(0f, false);
            com.lateshow.app.util.PlayHeaders.diag("rotate -> posterH=" + posterH
                    + " pvH=" + playerHeightPx() + " heroH=" + playingHeroHeightPx());
            startPlayingShiftGuard();
        }
    }

    private int statusBarInsetPx() {
        View root = getView();
        if (root != null) {
            WindowInsetsCompat ins = ViewCompat.getRootWindowInsets(root);
            if (ins != null) {
                int top = ins.getInsets(WindowInsetsCompat.Type.statusBars()).top;
                if (top > 0) return top;
            }
        }
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : dp(24);
    }

    private int playerHeightPx() {
        // 用 DisplayMetrics 而不是 motion.getWidth()：onConfigurationChanged 时视图宽度
        // 还是旋转前的旧值，metrics 已经是新的 —— 画面高必须跟新尺寸走
        int w = getResources().getDisplayMetrics().widthPixels;
        return Math.round(w * 9f / 16f);
    }

    /** 播放态海报区（heroWrap）高度 = 状态栏让位 + 画面高；横屏放不下 16:9 时收成 posterH */
    private int playingHeroHeightPx() {
        int inset = statusBarInsetPx();
        int pvH = Math.min(playerHeightPx(), Math.max(dp(1), posterH - inset));
        return Math.min(posterH, inset + pvH);
    }

    /**
     * 播放态播放器吸顶：heroWrap 从半屏海报高收成「状态栏 + 16:9 画面」高。
     * heroBand（wrap_content）随之收短，信息带/内容列由布局自然上移，滚动内容总高度
     * 同步减少 shift —— 页面底部不再多出「海报高 - 播放器高」的空白（旧 translation
     * 方案的固有取舍，2026-11-18 用户要求移除）。退出播放时恢复海报高度。
     *
     * <p>MotionLayout 会吞 requestLayout、且测量规格不变时复用缓存尺寸 —— 改完 lp
     * 必须走 {@link #forceTraversal()}（markTreeDirty 清缓存 + DecorView 强制遍历）；
     * shiftGuard 每 120ms 校验实测高度，被吞再补。
     */
    private void applyPlayingHeroHeight(boolean playing) {
        if (heroWrap == null || getView() == null) return;
        ViewGroup.LayoutParams lp = heroWrap.getLayoutParams();
        if (lp == null) return;
        int want = playing ? playingHeroHeightPx() : Math.max(posterH, 1);
        if (lp.height != want) {
            lp.height = want;
            heroWrap.setLayoutParams(lp);
            forceTraversal();
        }
    }

    /**
     * 播放中位移守卫：播放态的「内容上弹」已改由布局承担（heroWrap 收成播放态高度，
     * 见 {@link #applyPlayingHeroHeight}），本守卫只做两件防御：
     * ① 播放态高度被别的流程（旋转补偿、进场动画等）改回海报高度时重新收短；
     * ② MotionLayout 复位子 View translationY 的场合清掉残留位移。
     * 每 120ms 校验一次；startInline 延迟 400ms 启动（避开进场动画），leaveInline 停止。
     */
    private final Runnable shiftGuard = new Runnable() {
        @Override public void run() {
            if (!inlineActive || getView() == null) return;
            int want = playingHeroHeightPx();
            if (heroWrap != null && heroWrap.getLayoutParams() != null
                    && heroWrap.getLayoutParams().height != want) {
                applyPlayingHeroHeight(true);
            } else if (heroWrap != null && heroWrap.getHeight() > 0
                    && Math.abs(heroWrap.getHeight() - want) > 2) {
                // lp 已改对但实测高度没跟上：布局遍历又被 MotionLayout 吞了，再强制一次
                forceTraversal();
            }
            if ((infoModule != null && infoModule.getTranslationY() != 0f)
                    || (contentCol != null && contentCol.getTranslationY() != 0f)) {
                movePlayingBand(0f, false);
            }
            getView().postDelayed(this, 120);
        }
    };

    private void startPlayingShiftGuard() {
        if (getView() != null) getView().postDelayed(shiftGuard, 400);
    }

    private void stopPlayingShiftGuard() {
        if (getView() != null) getView().removeCallbacks(shiftGuard);
    }

    /**
     * 清掉信息模块 / 内容列的残留位移。
     *
     * <p>历史方案（v1.5.13x）：播放态「内容上弹」用 translationY = -shift 平移实现，
     * 代价是滚动内容总高度不变，页面底部永远多出一段与位移等高的空白（2026-11-18
     * 用户反馈要求删掉）。现改为布局承担（见 {@link #applyPlayingHeroHeight}），
     * 本方法只作为 MotionLayout 复位 translationY 时的防御性清零，调用方一律传 0f。
     */
    private void movePlayingBand(float shift, boolean animate) {
        View[] targets = {infoModule, contentCol};
        for (View v : targets) {
            if (v == null) continue;
            v.animate().cancel();
            if (animate) {
                v.animate().translationY(shift).setDuration(240)
                        .setInterpolator(new DecelerateInterpolator(1.6f)).start();
            } else {
                v.setTranslationY(shift);
            }
        }
    }

    /**
     * 退出内嵌播放：播放器收起、海报区恢复原始高度（信息带/内容列由布局回落）。
     *
     * <p>播放态高度收短是布局改动（见 {@link #applyPlayingHeroHeight}），退出恢复
     * posterH 即可；海报立即回来，与高度恢复同帧对齐，无中间态。
     */
    private void leaveInline() {
        if (!inlineActive) return;
        inlineActive = false;
        // 退出播放态：状态栏恢复进入前的颜色与白色图标
        applyPlayingStatusBar(false);
        com.lateshow.app.util.PlayerPanel.dismissPanel();  // 聚合面板是悬浮窗，退播放态前先收
        if (playerContainer != null && playerView != null) {
            // 常驻布局：只隐藏、不 GONE（见 onViewCreated 注释）
            playerContainer.setAlpha(0f);
            playerView.setUseController(false);
        }
        View playerTools = getView() != null ? getView().findViewById(R.id.playerTools) : null;
        if (playerTools != null) playerTools.setVisibility(View.GONE);
        if (btnPlayCover != null) {
            // 收起播放态回海报：仅当详情数据已加载成功才亮出播放按钮
            btnPlayCover.setVisibility(detailShown ? View.VISIBLE : View.GONE);
        }
        // 海报立刻回来（播放器下面一直是它，不淡入就不会闪白）
        if (cover != null) {
            cover.animate().cancel();
            cover.setAlpha(1f);
        }
        // 容器 topMargin 常驻状态栏让位、不随播放态回拨（见 onViewCreated 注释）
        if (bandAnim != null) bandAnim.cancel();
        applyBandTint(0f);      // 信息带配色已恒为海报态（见 startInline 注释），这里兜底归零
        // 内容列回原位（位移清零）+ 海报区高度恢复（buildClosedState 按海报原始高度
        // 算收起终点，两者必须一致）；海报已立即回来，高度恢复与海报出现同帧对齐
        stopPlayingShiftGuard();
        movePlayingBand(0f, false);
        applyPlayingHeroHeight(false);
        buildClosedState();
    }

    private void startInline(String url, long startMs) {
        curUrl = url;
        inlineActive = true;
        // 播放态：状态栏刷成与简介区同源的浅底 + 深色图标（退出时还原）
        applyPlayingStatusBar(true);
        triedHtmlResolve = false;
        headerRetry = false;
        // 播放器盖在海报之上（海报不隐藏在下面）：收起时播放器淡出，露出的仍是那面海报
        // 常驻布局：容器已在视图树里（尺寸早已就绪），这里只切透明度（见 onViewCreated 注释）
        playerContainer.setAlpha(1f);
        playerView.setUseController(true);
        View playerTools = getView() != null ? getView().findViewById(R.id.playerTools) : null;
        if (playerTools != null) playerTools.setVisibility(View.VISIBLE);
        com.lateshow.app.util.PlayHeaders.diag("inline show pv=" + playerView.getWidth() + "x"
                + playerView.getHeight()
                + " attached=" + playerContainer.isAttachedToWindow()
                + " rootAttached=" + (getView() != null && getView().isAttachedToWindow())
                + " hero=" + (heroWrap != null ? heroWrap.getHeight() : -1)
                + " scrollY=" + (scrollPlay != null ? scrollPlay.getScrollY() : -1));
        // 高度动画（内容上弹）仍需要一次遍历；若被吞掉也只是画面区偏高，不影响出画
        forceTraversal();
        // 从 GONE 切到 VISIBLE 的那一帧不一定会立刻重排（真机 2026-11-10 实测：容器保持
        // 0×0，播放器把画面纹理绑在 0 尺寸上 → 有声音没画面）。显式请求一次布局
        playerContainer.requestLayout();
        if (heroWrap != null) heroWrap.requestLayout();
        // 确保盖在海报与渐变之上（某些 ROM 上子 View 的合成顺序不完全按布局顺序）
        playerContainer.bringToFront();
        btnPlayCover.setVisibility(View.GONE);
        // 播放态：海报随即淡出，让位露出的那条由 heroBand 底色填充。
        // 信息带背景/文字配色不再随播放态切换（2026-11-18 用户要求：播放态与海报态
        // 同为 heroBand 深色 + 白字，系统状态栏也用 heroBand，见 applyPlayingStatusBar），
        // bandTint 恒为 0，animateBandTint 退役。
        if (cover != null) {
            cover.animate().cancel();
            cover.animate().alpha(0f).setDuration(180).start();
        }
        // 点「播放」时页面通常停在简介/选集处，滚回顶部让画面可见，否则会以为没播
        scrollPlay.smoothScrollTo(0, 0);
        // 播放器吸顶：海报区收成「状态栏 + 画面」高（布局承担上移，见
        // applyPlayingHeroHeight），信息带/内容列自然紧跟画面之下，滚动内容总高度
        // 同步收短 —— 页面底部不再多出「海报高 - 播放器高」的空白。
        // 位移清零防残留，随后 shiftGuard 每 120ms 校验高度与位移。
        movePlayingBand(0f, false);
        applyPlayingHeroHeight(true);
        // 位移守卫：MotionLayout 任何时候清掉 translationY 都会被拉回（含旋转场景）
        startPlayingShiftGuard();
        if (player == null) {
            httpFactory = new DefaultHttpDataSource.Factory()
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(10000)
                    .setReadTimeoutMs(30000)
                    // 真机实测（2026-11-10）：源站 CDN 对 ExoPlayer 默认 UA 返回 403，
                    // 浏览器 UA 可正常访问 —— 播放请求统一带浏览器 UA
                    .setUserAgent(com.lateshow.app.util.PlayHeaders.UA);
            // 播放器构建：DataSource 经 AdFilterDataSource 包装，m3u8 响应体在交还播放器前
            // 原位重写（剔除广告 run，内置规则本地执行）；分片请求不受影响，仍直连 CDN
            player = new ExoPlayer.Builder(requireContext())
                    .setMediaSourceFactory(new DefaultMediaSourceFactory(
                            new com.lateshow.app.util.AdFilterDataSource.Factory(httpFactory)))
                    .build();
            playerView.setPlayer(player);
            // 绑定时若画面容器还没量出尺寸（0×0），等首次布局完成再重新绑定画面纹理
            ensurePlayerSurfaceBound();
            // 控制栏/半透明遮罩超时自动隐藏。原来 2 秒太短：手指刚抬起来就已经消失了，
            // 很容易被当成「没有控制条」（真机 2026-11-13）。回到 media3 默认的 5 秒。
            playerView.setControllerShowTimeoutMs(5000);
            // 关掉控制条的自动弹出（默认 STATE_READY / playWhenReady 变化时会自动显示）：
            // 起播直接进入正常画面，不再先盖一层半透明遮罩 + 控制按钮 + 全屏按钮等 5 秒。
            // 轻点画面呼出/隐藏控制条的行为不受影响（toggle 走触摸逻辑，与 autoShow 无关）。
            playerView.setControllerAutoShow(false);
            // 点全屏按钮才进入横屏全屏
            playerView.setFullscreenButtonClickListener(v -> goFullscreen());
            // 播放设置聚合面板（倍速/广告提报/跳过片头片尾/复制地址/下载），内嵌与全屏共用；
            // 播放地址换集会变，用 UrlProvider 现取（与地址条一致，decorate 归一化后的直链）
            com.lateshow.app.util.PlayerPanel.attach(
                    getView().findViewById(R.id.btnGear), player,
                    () -> curPlayUrl != null
                            ? VodSyncApi.get().decorate(curPlayUrl)
                            : guessStreamUrl(curUrl));
            com.lateshow.app.util.PlayerPanel.applySavedSpeed(player);
            player.addListener(new Player.Listener() {
                @Override public void onPlaybackStateChanged(int state) {
                    syncKeepScreenOn();
                    if (state == Player.STATE_READY) {
                        long d = player.getDuration() / 1000;
                        if (d > 0) saveProgress(player.getCurrentPosition() / 1000, d);
                        // 插桩（部分视频无控制条/无法快进排查）：时间轴属性决定控制条行为
                        try {
                            androidx.media3.common.Timeline.Window w = player.getCurrentTimeline()
                                    .getWindow(player.getCurrentMediaItemIndex(),
                                            new androidx.media3.common.Timeline.Window());
                            com.lateshow.app.util.PlayHeaders.diag("inline ready dur=" + player.getDuration()
                                    + " winDur=" + (w.durationUs / 1000) + " winSeekable=" + w.isSeekable
                                    + " winLive=" + w.isLive() + " pvW=" + playerView.getWidth()
                                    + " pvH=" + playerView.getHeight());
                        } catch (Exception e) {
                            com.lateshow.app.util.PlayHeaders.diag("inline ready timeline info fail: " + e);
                        }
                    } else if (state == Player.STATE_ENDED) {
                        long d = player.getDuration() / 1000;
                        saveProgress(Math.max(0, d), d);
                        playNextAuto();
                    }
                }
                @Override public void onIsPlayingChanged(boolean p) {
                    updatePlayLabel();
                    syncKeepScreenOn();
                }
                // 视频尺寸就绪：内部画面帧（AspectRatioFrameLayout）按真实比例重新测量，
                // fit 模式才会正确加黑边（否则 16:9 内容被拉伸填满容器 = 画面变形）。
                // 这是一次 requestLayout，页面稳定或过渡中可能被 MotionLayout 吞掉
                // （layoutDuringTransition=honorRequest 已在布局上放开，这里再兜一次底）
                @Override public void onVideoSizeChanged(VideoSize videoSize) {
                    applyVideoSize(videoSize);
                    if (playerView != null) playerView.post(DetailFragment.this::forceTraversal);
                }
                // 黑屏自愈：首帧已渲染但画面容器仍 0x0（偶发：容器可见后未触发重排），
                // 立即强制重排一次，仍为 0 就在下一帧重新绑定画面纹理
                @Override public void onRenderedFirstFrame() {
                    if (playerView != null && (playerView.getWidth() == 0 || playerView.getHeight() == 0)) {
                        com.lateshow.app.util.PlayHeaders.diag(
                                "firstFrame but playerView " + playerView.getWidth() + "x"
                                        + playerView.getHeight() + " -> force relayout");
                        if (playerContainer != null) playerContainer.requestLayout();
                        playerView.requestLayout();
                        forceTraversal();
                        playerView.post(DetailFragment.this::ensurePlayerSurfaceBound);
                    }
                }
                @Override public void onPlayerError(PlaybackException error) {
                    com.lateshow.app.util.PlayHeaders.diag("error " + error.getErrorCodeName()
                            + " msg=" + error.getMessage()
                            + " raw=" + curRawUrl + " stream=" + curPlayUrl);
                    // 插桩：完整 cause 链（HttpDataSourceException 的 message 里带具体 IO 细节）
                    for (Throwable c = error.getCause(); c != null; c = c.getCause()) {
                        com.lateshow.app.util.PlayHeaders.diag("  cause " + c.getClass().getSimpleName()
                                + ": " + c.getMessage());
                    }
                    // 有些源站的 "播放地址" 其实是一个网页播放页，ExoPlayer 拿到 HTML 必然失败：
                    // 先尝试从页面里把真正的 m3u8 抠出来重试一次，还不行才提示（并建议换线路）
                    if (!triedHtmlResolve && isPlayPage(curRawUrl)) {
                        triedHtmlResolve = true;
                        resolvePlayPage(curRawUrl, curStartMs);
                        return;
                    }
                    // UA 防盗链兜底：首次失败（典型 403）带同源 Referer 重试一次
                    if (!headerRetry) {
                        headerRetry = true;
                        com.lateshow.app.util.PlayHeaders.diag("retry with Referer " + curPlayUrl);
                        playUrl(curRawUrl, curStartMs);
                        return;
                    }
                    // 线路兜底（真机 2026-11-10：源站目录已删除 → index.m3u8 恒定 404）：
                    // 地址失效是「这一条线路的地址过期」，不是视频没资源 —— 自动换到同一集
                    // 在其它线路的地址，用户无感继续看，成功率远高于直接报错
                    if (isHttpStatusError(error) && tryNextLineFallback(error)) return;
                    toast("播放失败：" + describe(error) + "，可试试切换线路");
                    // 失败不再停留在「播放中」的空壳态：收起播放器、恢复海报（真机截图 1 的灰屏）
                    leaveInline();
                }
            });
            attachSeekGesture();
            saveHandler.postDelayed(saveTick, 5000);
        }
        // 智能去广告：按 TTL 拉取后端规则包 + 冲刷命中上报（老后端无 adfilter 能力时静默跳过）
        com.lateshow.app.util.AdFilter.ensureFresh();
        playUrl(url, startMs);
        // 排障（真机 2026-11-10「有声音没画面」）：记录容器可见后的实际尺寸，
        // 若下一帧仍是 0x0 说明重排被跳过，配合 onRenderedFirstFrame 的自愈兜底
        if (playerView != null) {
            playerView.post(() -> com.lateshow.app.util.PlayHeaders.diag(
                    "inline layout hero=" + (heroWrap != null ? heroWrap.getHeight() : -1)
                            + " container=" + (playerContainer != null ? playerContainer.getWidth() + "x" + playerContainer.getHeight() : "null")
                            + " pv=" + playerView.getWidth() + "x" + playerView.getHeight()));
        }
    }

    /**
     * 画面绑定自愈（真机 2026-11-10，第二种情况必现）。
     *
     * <p>现象：第二次进详情页点「继续播放」，声音正常但画面全黑。日志显示绑定播放器那一刻
     * playerContainer / playerView 都是 0×0，之后解码器照常启动（720×1280）却再没重排
     * —— 画面纹理被绑在 0 尺寸上，等于没有画面。
     *
     * <p>处理：绑定时尺寸为 0 → 标记待修复，按 120ms 步进最多重试 8 次（每次先强制重排
     * 海报区高度，让 GONE→VISIBLE 的子树真正量出尺寸）；一旦量出宽高就重新绑定一次播放器
     * （media3 会重建画面纹理），保证纹理尺寸与视图一致。
     */
    /** 最近一次视频尺寸（已折算旋转角），旋转 / 重绑画面后用于重新下发比例 */
    private int vidW = 0, vidH = 0;

    /**
     * 记下视频真实尺寸，并立刻把比例下发给播放器。
     *
     * <p>media3 只在 onVideoSizeChanged 事件那一刻把比例写给内部的 AspectRatioFrameLayout。
     * 该值一旦停在 0，ARFL 的语义就是「填满容器」—— 720×1280 的竖屏视频会被拉成
     * 1080×608（16:9），画面横向畸形；控制条叠在同一个 PlayerView 上，也跟着一起错位。
     * 真机 2026-11-13 复现：竖屏短剧在详情页小窗播放时画面铺满且变形、控件全部不可见。
     *
     * <p>这里不再依赖事件时序与 ARFL 内部状态：自己算比例并显式下发，幂等可重复调用。
     */
    private void applyVideoSize(VideoSize vs) {
        if (vs == null) return;
        com.lateshow.app.util.PlayHeaders.diag("videosize raw=" + vs.width + "x" + vs.height
                + " rot=" + vs.unappliedRotationDegrees + " par=" + vs.pixelWidthHeightRatio);
        int w = vs.width, h = vs.height;
        if (w <= 0 || h <= 0) return;
        // 画面纹理是 TextureView，不会像 SurfaceView 那样由系统代转；
        // 旋转角必须在这里折算成宽高，否则竖屏流会被当成横屏比例
        if (vs.unappliedRotationDegrees == 90 || vs.unappliedRotationDegrees == 270) {
            int t = w;
            w = h;
            h = t;
        }
        vidW = w;
        vidH = h;
        applyVideoAspect();
    }

    /**
     * 把缓存的比例落到 PlayerView 内部的内容帧上。
     *
     * <p>只调 AspectRatioFrameLayout.setAspectRatio() 不够：它靠 requestLayout 触发重测，
     * 而详情页的 MotionLayout 会吞掉页面稳定后的 requestLayout（项目已知坑，真机
     * 2026-11-13 实测 ARFL 始终停在 1080x608 = 视频被拉满 16:9）。这里直接把内容帧的
     * LayoutParams 钉成「按视频比例 fit 进画面区」的精确尺寸并居中，再延迟复查，
     * 尺寸不对就继续钉，直到生效为止。
     */
    private void applyVideoAspect() {
        if (playerView == null || vidW <= 0 || vidH <= 0) return;
        androidx.media3.ui.AspectRatioFrameLayout arfl = findContentFrame();
        if (arfl == null) return;
        final float aspect = (float) vidW / (float) vidH;
        arfl.setAspectRatio(aspect);
        pinContentFrame(arfl, aspect, 0);
    }

    private androidx.media3.ui.AspectRatioFrameLayout findContentFrame() {
        for (int i = 0; i < playerView.getChildCount(); i++) {
            View c = playerView.getChildAt(i);
            if (c instanceof androidx.media3.ui.AspectRatioFrameLayout) {
                return (androidx.media3.ui.AspectRatioFrameLayout) c;
            }
        }
        return null;
    }

    /** 把内容帧尺寸钉成 fit(aspect) 的精确值；未生效则延迟复查（最多 20 次，120ms 一次） */
    private void pinContentFrame(androidx.media3.ui.AspectRatioFrameLayout arfl, float aspect, int tries) {
        if (playerView == null || tries > 20) return;
        int cw = playerView.getWidth(), ch = playerView.getHeight();
        if (cw <= 0 || ch <= 0) {
            playerView.postDelayed(() -> pinContentFrame(arfl, aspect, tries + 1), 120);
            return;
        }
        int w, h;
        if ((float) cw / ch > aspect) {
            h = ch;
            w = Math.round(ch * aspect);
        } else {
            w = cw;
            h = Math.round(cw / aspect);
        }
        if (arfl.getWidth() == w && arfl.getHeight() == h) return;   // 已生效，停止复查
        arfl.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                w, h, android.view.Gravity.CENTER));
        playerView.requestLayout();
        forceTraversal();
        com.lateshow.app.util.PlayHeaders.diag("aspect pin " + vidW + "x" + vidH
                + " -> " + w + "x" + h + " (try " + tries + ") pv=" + cw + "x" + ch);
        playerView.postDelayed(() -> pinContentFrame(arfl, aspect, tries + 1), 120);
    }

    private void ensurePlayerSurfaceBound() {
        if (playerView == null || player == null) return;
        if (playerView.getWidth() > 0 && playerView.getHeight() > 0) return;
        com.lateshow.app.util.PlayHeaders.diag("bind with 0x0 view -> heal scheduled");
        surfaceHealTries = 0;
        healSurfaceStep();
    }

    /**
     * 强制一次真正的布局遍历（真机 2026-11-10 定位到的根因所在）。
     *
     * <p>证据：第二次进详情页点「继续播放」时，{@code heroWrap.getLayoutParams().height}
     * 已经从 1117 改成 713，但 {@code getHeight()} 一秒内一直是 1117，容器也一直 0×0 ——
     * 参数改了却从来没发生遍历。对照成功的那次：是在页面刚创建、初始布局还没跑完时点的播放，
     * 请求被合并进当次遍历才生效。结论：页面稳定后再发 requestLayout，中间某个父容器
     * （根是 MotionLayout）把它吞掉了，ViewRootImpl 始终没拿到脏标记。
     *
     * <p>所以这里绕开所有中间层，直接对 DecorView 发起 requestLayout —— 它的 parent 就是
     * ViewRootImpl，请求一定能落到遍历队列里。
     */
    private void forceTraversal() {
        View root = getView();
        if (root == null) return;
        // 关键（真机 2026-11-14 定位）：光靠 requestLayout 不够，MotionLayout 会吞掉它。
        //   · MotionLayout.requestLayout()：处于转场态（mCurrentState==UNSET）且
        //     layoutDuringTransition=honorRequest 时，只对直接子 View 做插值，不向父级传递；
        //   · 即便真的跑起来，MotionLayout.onMeasure() 在「测量规格没变」时也不会调
        //     ConstraintLayout.onMeasure()，只按缓存尺寸 setMeasuredDimension —— 运行时新加的
        //     子 View（选集行、推荐卡）永远拿不到测量，表现就是整块停在初始 0×0/INVISIBLE。
        //   用户实测佐证：竖屏进详情不显示，切横屏显示；横屏进详情不显示，切竖屏显示 ——
        //   任何改变测量规格的遍历都会让内容出现，正是这条分支被复用了。
        //
        // 做法：先让整棵子树带上脏标记（markHierarchyDirty 会连带清掉缓存的测量结果），
        // 再从 DecorView 发起一次强制遍历，绕开所有中间父容器的拦截。
        markTreeDirty(root);
        root.requestLayout();
        root.forceLayout();
        View decor = root.getRootView();
        if (decor != null && decor != root) {
            decor.requestLayout();
            decor.forceLayout();
            decor.invalidate();
        }
    }

    /**
     * 给子树所有 View 打上 forceLayout 标记（等价于逐个调用 {@link View#forceLayout()}）。
     *
     * <p>ConstraintLayout/ MotionLayout 只认自己 {@code mDirtyHierarchy} 与缓存的
     * {@code mLastMeasureWidth/Height}：只要缓存还在、又判断「规格没变」，就会直接复用旧尺寸。
     * {@code View.forceLayout()} 会把 mPrivateFlags 的 PFLAG_FORCE_LAYOUT 置上，父容器在
     * 收集脏标记时一定会把它算作需要重新测量，从而逼出真正的 {@code onMeasure}。
     */
    private void markTreeDirty(View v) {
        if (v == null) return;
        try {
            v.forceLayout();
        } catch (Exception ignore) {
            // 极端情况下（View 已 detach）忽略即可
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) markTreeDirty(g.getChildAt(i));
        }
    }

    private void healSurfaceStep() {
        if (playerView == null || player == null) return;
        int w = playerView.getWidth();
        int h = playerView.getHeight();
        if (w > 0 && h > 0) {
            // 尺寸就绪：重新绑定一次，让画面纹理按新尺寸重建
            com.lateshow.app.util.PlayHeaders.diag(
                    "view " + w + "x" + h + " -> rebind surface (try " + surfaceHealTries + ")");
            playerView.setPlayer(null);
            playerView.setPlayer(player);
            // 重绑会丢掉 media3 内部缓存的比例（不再补发 onVideoSizeChanged），必须自己补
            applyVideoAspect();
            return;
        }
        if (surfaceHealTries == 0 || surfaceHealTries == 4) {
            com.lateshow.app.util.PlayHeaders.diag("heal#" + surfaceHealTries
                    + " pv=0x0 vis=" + (playerContainer != null ? playerContainer.getVisibility() : -1)
                    + " attached=" + playerView.isAttachedToWindow()
                    + " shown=" + playerView.isShown()
                    + " hero=" + (heroWrap != null ? heroWrap.getHeight() : -1)
                    + " heroLp=" + (heroWrap != null && heroWrap.getLayoutParams() != null
                        ? heroWrap.getLayoutParams().height : -1)
                    + " req=" + (heroWrap != null && heroWrap.isLayoutRequested())
                    + " scrollY=" + (scrollPlay != null ? scrollPlay.getScrollY() : -1));
        }
        if (surfaceHealTries >= 15) {
            // 1.8 秒仍量不出尺寸：内嵌画面救不回来，直接切全屏播放器 ——
            // 宁可换个界面，也不要「有声音没画面」的黑屏
            com.lateshow.app.util.PlayHeaders.diag("inline surface dead -> open fullscreen player");
            fallbackToFullscreen();
            return;
        }
        surfaceHealTries++;
        // 画面区尺寸已在初始布局定死（见 onViewCreated 注释），不再摆弄布局参数 ——
        // MotionLayout 会吞掉页面稳定后的 requestLayout，摆弄也没用。只做两件事：
        // 强制遍历 + 摘挂重建画面纹理
        if (surfaceHealTries > 6) {
            // 摘挂一次 PlayerView：清掉测量缓存，并让 media3 重新建画面纹理
            if (playerContainer instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) playerContainer;
                if (playerView.getParent() == g) {
                    g.removeView(playerView);
                    g.addView(playerView, 0);
                }
            }
            if (playerContainer != null) {
                playerContainer.setVisibility(View.GONE);
                playerContainer.setVisibility(View.VISIBLE);
            }
        }
        if (playerContainer != null) playerContainer.requestLayout();
        playerView.requestLayout();
        forceTraversal();   // 关键：绕开 MotionLayout，直接让 ViewRootImpl 重新遍历
        playerView.postDelayed(this::healSurfaceStep, 120);
    }

    /** 内嵌画面救不回来时的兜底：收起内嵌、带当前进度进全屏播放器（保证有画面能看到） */
    private void fallbackToFullscreen() {
        long pos = player != null ? player.getCurrentPosition() : 0;
        leaveInline();
        if (player != null) player.pause();
        if (pos > 0) curStartMs = pos;
        try {
            goFullscreen();
            toast("内嵌画面异常，已切换到全屏播放");
        } catch (Exception ignore) {
            // Fragment 已不可用：什么都不做，交给正常的生命周期收尾
        }
    }

    /** 真正下发给播放器的地址：网页播放页先归一化成直链（见 {@link #guessStreamUrl}） */
    private void playUrl(String rawUrl, long startMs) {
        if (player == null || httpFactory == null) return;
        curRawUrl = rawUrl;
        curStartMs = startMs;
        curPlayUrl = guessStreamUrl(rawUrl);
        String playUrl = VodSyncApi.get().decorate(curPlayUrl);
        // 防盗链重试：首次失败后带同源 Referer 再请求一次（UA 已固定浏览器标识）
        httpFactory.setDefaultRequestProperties(
                com.lateshow.app.util.PlayHeaders.props(curPlayUrl, headerRetry));
        com.lateshow.app.util.PlayHeaders.diag("play " + playUrl
                + " startMs=" + startMs + " referer=" + headerRetry);
        // 切换线路 / 自动连播换集时，地址条同步显示真正在播的直链
        com.lateshow.app.util.StreamBar.bind(getView(), playUrl);
        player.setMediaItem(MediaItem.fromUri(playUrl), Math.max(0, startMs));
        player.prepare();
        if (restorePaused) {
            // 配置重建后恢复画面与续播位置，但保持暂停，由用户点播放再出声（A-12）
            restorePaused = false;
            player.setPlayWhenReady(false);
        } else {
            player.play();
        }
        // 用户点推送时还没起播：此刻地址已确定，补推一次
        if (pushAfterStart) {
            pushAfterStart = false;
            doPushToTv();
        }
    }

    /**
     * 一键推送到电视：把当前真正在播的直链发给同一局域网里的 Selene-TV。
     *
     * <p>还没起播时先起播再推（置 {@link #pushAfterStart}，由 {@link #playUrl} 在地址确定后补推），
     * 否则用户得先手动点一次播放才有东西可推。
     */
    private void pushToTv() {
        if (!PrefStore.get().hasPushTarget()) {
            toast("还没设置电视地址：设置 → 电视推送");
            return;
        }
        if (curPlayUrl == null || curPlayUrl.isEmpty()) {
            pushAfterStart = true;
            toast("正在解析播放地址…");
            playCurrent(0);
            // 兜底：起播失败时别让标记一直挂着，否则下次正常播放会突然推送
            if (getView() != null) getView().postDelayed(() -> pushAfterStart = false, 5000);
            return;
        }
        doPushToTv();
    }

    /** 真正执行推送。地址取 decorate 之后的 —— 与全屏播放页保持同一口径。 */
    private void doPushToTv() {
        if (curPlayUrl == null || curPlayUrl.isEmpty()) {
            toast("还没有可推送的地址");
            return;
        }
        String host = PrefStore.get().pushHost();
        int port = PrefStore.get().pushPort();
        String url = VodSyncApi.get().decorate(curPlayUrl);
        String name = title == null ? "" : title;
        if (curEp >= 0) {
            String ep = epName(curEp);
            if (ep != null && !ep.isEmpty()) name = name + " · " + ep;
        }
        toast("正在推送到 " + host + ":" + port);
        com.lateshow.app.util.PushClient.push(host, port, url, name,
                com.lateshow.app.util.PlayHeaders.UA, new com.lateshow.app.util.PushClient.Cb() {
                    @Override public void onOk(String msg) {
                        if (!isAdded()) return;
                        toast(msg);
                    }

                    @Override public void onErr(String msg) {
                        if (!isAdded()) return;
                        toast(msg);
                    }
                });
    }

    private static final String[] MEDIA_EXT =
            {".m3u8", ".mp4", ".flv", ".mkv", ".ts", ".mov", ".webm"};

    /** 是否已经是可直接播放的媒体地址（按扩展名判断，查询串先去掉） */
    private static boolean looksLikeMedia(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String u = url.toLowerCase();
        int q = u.indexOf('?');
        if (q > 0) u = u.substring(0, q);
        for (String ext : MEDIA_EXT) {
            if (u.endsWith(ext)) return true;
        }
        return false;
    }

    /**
     * 是否「网页播放页」形态（{@code https://play.xxx.com/play/AbCd1234}）。
     *
     * <p>只对这种形态做归一化：真实数据里 556 条无扩展名地址全部长这样，而且正好都是
     * 700+ 集的长剧；而其它无扩展名的地址（带参数的转发接口等）本来就是能播的，
     * 不能去动它。
     */
    private static boolean isPlayPage(String url) {
        if (TextUtils.isEmpty(url) || looksLikeMedia(url)) return false;
        String u = url;
        int q = u.indexOf('?');
        if (q > 0) u = u.substring(0, q);
        return u.matches(".*/play/[^/]+/?");
    }

    /**
     * 网页播放页 → 直链。
     *
     * <p>这类站点页面里的播放源就是同路径下的 {@code index.m3u8}，先按这个规则拼一次，
     * 播放器报错再退回去解析 HTML（见 {@link #resolvePlayPage}）。
     */
    private static String guessStreamUrl(String url) {
        if (!isPlayPage(url)) return url;
        String s = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        return s + "/index.m3u8";
    }

    /** 兜底：抓播放页 HTML，把里面第一个 m3u8 地址抠出来再播一次 */
    private void resolvePlayPage(final String rawUrl, final long startMs) {
        new Thread(() -> {
            String found = null;
            try {
                okhttp3.Request req = new okhttp3.Request.Builder()
                        .url(rawUrl)
                        .header("User-Agent", UA_MOBILE)
                        .build();
                try (okhttp3.Response resp = pageHttp.newCall(req).execute()) {
                    String body = resp.body() != null ? resp.body().string() : "";
                    java.util.regex.Matcher m = M3U8_PATTERN.matcher(body);
                    if (m.find()) found = m.group();
                }
            } catch (Exception ignore) {
                // 抓不到就按失败处理，下面统一提示
            }
            final String url = found;
            new Handler(Looper.getMainLooper()).post(() -> {
                if (!isAdded() || player == null) return;
                if (url != null) {
                    triedHtmlResolve = false;   // 换了地址重新给一次机会
                    playUrl(url, startMs);
                } else {
                    toast("该线路仅网页播放，请切换线路");
                }
            });
        }).start();
    }

    /** 取 HTTP 状态码（403/404 这类「地址被拒/已删除」才能靠换线路救；0 表示不是 HTTP 层错误） */
    private static int httpStatusOf(PlaybackException e) {
        Throwable c = e != null ? e.getCause() : null;
        if (c instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
            return ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) c).responseCode;
        }
        return 0;
    }

    private static boolean isHttpStatusError(PlaybackException e) {
        if (e == null) return false;
        if (e.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) return true;
        int code = httpStatusOf(e);
        return code == 403 || code == 404 || code == 410 || code == 500 || code == 502 || code == 503;
    }

    /**
     * 线路级兜底：当前集的地址已失效（源站删目录 → 恒定 404，或 CDN 403）时，
     * 自动换到「同一集、别的线路」再播一次。
     *
     * <p>真机实测（2026-11-10）：{@code vip.ffzy-play10.com/20261109/75835_f44305f2/index.m3u8}
     * 在 PC、手机浏览器上一律 404（同域根路径 403 = nginx 正常目录禁止，其它视频正常），
     * 说明是源站把该目录删了 —— 这种地址 App 侧无法「修好」，但视频在别的线路仍然有货。
     * 所以处理方式是换线路，而不是弹错误。
     */
    private boolean tryNextLineFallback(PlaybackException error) {
        if (lineFallbackTries >= 2) return false;
        List<Models.PlayLine> ls = playList();
        if (ls.size() < 2) return false;
        long resumeMs = player != null && player.getCurrentPosition() > 0
                ? player.getCurrentPosition() : curStartMs;
        for (int k = 1; k < ls.size(); k++) {
            int idx = (curLine + k) % ls.size();
            Models.PlayLine pl = ls.get(idx);
            if (pl == null || !pl.isPlayable() || pl.episodes == null
                    || curEp >= pl.episodes.size()) continue;
            Models.Episode e = pl.episodes.get(curEp);
            if (e == null || TextUtils.isEmpty(e.url) || !e.isPlayable()) continue;
            lineFallbackTries++;
            curLine = idx;
            String name = pl.name != null && !pl.name.isEmpty() ? pl.name : "线路" + (idx + 1);
            com.lateshow.app.util.PlayHeaders.diag("line " + curLine + " dead (" + describe(error)
                    + ") -> fallback to " + name + " resume=" + resumeMs);
            renderLines();
            renderEpisodes();
            toast("该线路地址已失效，已切到「" + name + "」");
            startInline(e.url, resumeMs);
            return true;
        }
        return false;
    }

    private static String describe(PlaybackException e) {
        if (e == null) return "未知错误";
        switch (e.errorCode) {
            case PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS:
                int code = httpStatusOf(e);
                if (code == 404 || code == 410) return "该集地址已失效（" + code + "）";
                if (code == 403) return "源站拒绝访问（403 防盗链）";
                return code > 0 ? "源站返回异常（" + code + "）" : "源站拒绝访问（403 防盗链或地址失效）";
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED:
                return "网络连接失败";
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT:
                return "网络超时";
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED:
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED:
                return "该地址不是视频流";
            default:
                return "解码失败(" + e.getErrorCodeName() + ")";
        }
    }

    /** 内嵌播放/缓冲期间保持屏幕常亮；暂停、播完、idle 时恢复系统息屏策略 */
    /**
     * 多集视频：一集播完自动接下一集。
     *
     * <p>最后一集停住（不回到第一集），单集视频直接结束；
     * 换集时同步刷新选集高亮与分页位置，避免高亮还停在上集。
     */
    private void playNextAuto() {
        List<Models.Episode> eps = currentEpisodes();
        if (eps.size() <= 1) return;
        // A-29：连播跳过后端标记为不可播的集，落在下一集可播的直接播放
        int next = nextPlayable(eps, curEp + 1);
        if (next < 0) return;
        curEp = next;
        epPage = curEp / Math.max(1, epPageSize);
        renderEpisodes();
        if (lines.getAdapter() != null) lines.getAdapter().notifyDataSetChanged();
        toast("自动播放第 " + (next + 1) + " 集");
        playCurrent(0);
    }

    private void syncKeepScreenOn() {
        if (playerView == null) return;
        boolean on = player != null && player.getPlayWhenReady()
                && player.getPlaybackState() != Player.STATE_IDLE
                && player.getPlaybackState() != Player.STATE_ENDED;
        playerView.setKeepScreenOn(on);
    }

    /** 横向滑动手势快进/快退（内嵌窗口）：划满全宽 = 总时长 1/2，半屏 = 1/4 */
    private void attachSeekGesture() {
        GestureSeek.attach(playerView, 0.5f, new GestureSeek.Callback() {
            @Override public long durationMs() { return player != null ? player.getDuration() : 0; }
            @Override public long positionMs() { return player != null ? player.getCurrentPosition() : 0; }
            @Override public void onSeekStart() {
                if (playerView.isControllerFullyVisible()) playerView.hideController();
                seekOverlay.setVisibility(View.VISIBLE);
            }
            @Override public void onSeekPreview(long targetMs, String previewText) {
                seekOverlay.setText(previewText);
            }
            @Override public void onSeekEnd(long targetMs) {
                seekOverlay.setVisibility(View.GONE);
                if (player != null) player.seekTo(targetMs);
            }
            @Override public void onTap() {
                if (playerView.isControllerFullyVisible()) playerView.hideController();
                else playerView.showController();
            }
            // 常驻布局下播放器一直「在场上」，未播放时必须放行触摸，
            // 否则海报的播放按钮/下拉手势会被这个透明层挡住
        }, null, () -> inlineActive && player != null);
    }

    /** 点全屏按钮：暂停内嵌播放并携带当前进度进入横屏全屏 */
    private void goFullscreen() {
        if (player == null || curUrl == null) return;
        com.lateshow.app.util.PlayerPanel.dismissPanel();  // 聚合面板是悬浮窗，先收再进全屏
        long pos = player.getCurrentPosition();
        player.pause();
        Intent it = new Intent(requireContext(), PlayerActivity.class);
        it.putExtra("url", curPlayUrl != null ? curPlayUrl : guessStreamUrl(curUrl));
        it.putExtra("title", title + " · " + epName(curEp));
        it.putExtra("slug", slug);
        it.putExtra("vodId", vodId);
        it.putExtra("epIndex", curEp);
        it.putExtra("lineIndex", curLine);                    // 兼容字段（旧版全屏播放器）
        it.putExtra("lineKey", lineStableKey(curLine));      // 稳定键：退出全屏写历史时用它
        it.putExtra("epName", epName(curEp));
        it.putExtra("pic", pic != null ? pic : (detail != null ? detail.vodPic : null));
        it.putExtra("remarks", remark);
        it.putExtra("sourceName", sourceName);
        it.putExtra("startMs", pos);
        fsLauncher.launch(it);
        // 进出全屏都用「放大/缩小 + 淡入淡出」接住，不再是系统默认的左右滑
        if (getActivity() != null) {
            getActivity().overridePendingTransition(R.anim.fs_in, R.anim.fs_out);
        }
    }

    /** 每 5 秒落一次播放进度（收藏/历史页可实时展示），顺带做「跳过片尾」检查 */
    private final Runnable saveTick = new Runnable() {
        @Override public void run() {
            if (player != null && player.isPlaying()) {
                long d = player.getDuration() > 0 ? player.getDuration() / 1000 : 0;
                saveProgress(player.getCurrentPosition() / 1000, d);
                skipEndingIfNeeded();
            }
            saveHandler.postDelayed(this, 5000);
        }
    };

    /** 播放位置进入「片尾区间」时直接跳到结尾结束播放 */
    private void skipEndingIfNeeded() {
        int skip = PrefStore.get().skipEndingSec();
        if (skip <= 0 || player == null) return;
        long dur = player.getDuration();
        if (dur <= 0) return;
        if (player.getCurrentPosition() >= dur - skip * 1000L) {
            player.seekTo(dur); // 触发 STATE_ENDED，进度按播完保存
        }
    }

    private void saveProgress(long playedSec, long totalSec) {
        // 入参是「过滤后时间轴」上的位置（播放器 reported 的就是它）；历史语义是
        // 「这部剧看到哪」，必须换回原始时间轴，否则开一次去广告就把记录往后推一个广告时长。
        if (curPlayUrl != null) {
            playedSec = com.lateshow.app.util.AdFilter
                    .unmapPosition(curPlayUrl, playedSec * 1000L) / 1000;
            if (totalSec > 0) {
                totalSec = com.lateshow.app.util.AdFilter
                        .unmapPosition(curPlayUrl, totalSec * 1000L) / 1000;
            }
        }
        List<Models.Episode> eps = currentEpisodes();
        Models.Episode e = eps.isEmpty() ? null : eps.get(Math.min(curEp, eps.size() - 1));
        PrefStore.HistItem item = new PrefStore.HistItem();
        item.slug = slug;
        item.sourceName = sourceName;
        item.vodId = vodId;
        item.title = title;
        item.pic = pic != null ? pic : (detail != null ? detail.vodPic : null);
        item.remarks = remark;
        item.typeName = detail != null ? detail.typeName : null;
        item.content = detail != null ? detail.vodContent : null;
        item.epCount = epCountOf(detail);
        item.cached = detail != null; // 播放数据在 playCurrent 时已落盘
        item.lineIndex = curLine;     // 兼容字段
        int key = lineStableKey(curLine);
        item.lineKey = key >= 0 ? Integer.valueOf(key) : null;  // v1.11.0 稳定线路键
        item.epIndex = curEp;
        item.epName = e != null ? e.name : null;
        item.playedSec = playedSec;
        item.totalSec = totalSec;
        item.lastPlayedAt = System.currentTimeMillis();
        PrefStore.get().saveHist(item);
    }

    // ==================== 工具 ====================

    /**
     * 详情页内跳到另一部片（相关推荐 / 相同演员）。
     *
     * <p>转场：把被点的那张卡片的封面当作「卡片坐标」传给新详情页，新页从这张封面形变展开；
     * 旧详情页不销毁、进栈变成下一级，新页展开完成后由 {@link MainActivity} 盖住它（见 setOnEnterEnd）。
     * 返回手势每次出栈一级：详情 → 播放页 → 列表页。
     *
     * @param source 被点卡片的封面 ImageView；为 null 时（例如数据里没有封面视图）退化为直接展开
     */
    private void openOther(String s, long id, String t, String p, String r, String srcName, View source) {
        if (!(getActivity() instanceof MainActivity)) return;
        final MainActivity act = (MainActivity) getActivity();
        final CardItem item = new CardItem();
        item.slug = s;
        item.vodId = id;
        item.title = t;
        item.pic = p;
        item.remark = r;
        item.sourceName = srcName;
        // 延后一帧再换页：当前这次点击还在这张卡片的 onClick 里，等事件分发结束再拆视图
        new Handler(Looper.getMainLooper()).post(() -> {
            if (act.isFinishing() || act.isDestroyed()) return;
            act.openDetail(item, source);
        });
    }

    private int getColor(int id) {
        return requireContext().getColor(id);
    }

    /** 强调色：主题引擎开启时取当前方案主色，否则回退内置橙 */
    private int accent() {
        if (PrefStore.get().themeEngineOn()) {
            return com.lateshow.app.theme.ThemeEngine.accentOf(requireContext());
        }
        return getColor(R.color.acc);
    }

    /** 选集/线路底：选中态用方案主色（引擎关闭回退内置 bg_episode_current） */
    private android.graphics.drawable.Drawable episodeBg(boolean sel) {
        return sel
                ? com.lateshow.app.theme.ThemeEngine.accentEpisodeBg(requireContext())
                : ContextCompat.getDrawable(requireContext(), R.drawable.bg_episode);
    }

    /** 主按钮底（播放 / 重新加载）：主题引擎开启时用方案主色，否则回退 bg_btn_main */
    private android.graphics.drawable.Drawable accentBtnBg() {
        return com.lateshow.app.theme.ThemeEngine.accentButtonBg(requireContext());
    }

    // ---------- 自定义主题 ----------

    @Override
    public void onThemeChanged() {
        if (!isAdded() || getContext() == null) return;
        boolean on = PrefStore.get().themeEngineOn();
        // 页面底色固定与内容区同源（ink900），不随方案变化（见 onViewCreated 的 pageBg 注释）；
        // 收藏色随新方案刷新
        // 品牌 loading 的三角跟随方案主色
        if (brandLoading != null) {
            brandLoading.setAccentColor(on
                    ? com.lateshow.app.theme.ThemeEngine.accentOf(requireContext())
                    : getColor(R.color.brandTri));
        }
        // 信息带立即跟上新底色（不必等下一次播放态迁移）
        if (infoBg != null) applyBandTint(bandTint);
        // MainActivity.applyRuntimeTheme 会重设系统状态栏为方案色：详情页在场时
        // 按当前状态覆盖回去（海报态透明 / 播放态 ink900）
        android.app.Activity ta = getActivity();
        if (ta != null && ta.getWindow() != null && posterBarOverridden) {
            ta.getWindow().setStatusBarColor(inlineActive
                    ? getColor(R.color.ink900) : android.graphics.Color.TRANSPARENT);
        }
        // 选集 / 线路 / 明星 Tab 的选中底、源站胶囊圆点、主按钮随新方案重绘
        if (epGrid != null) renderEpisodes();
        if (lines != null && lines.getAdapter() != null) lines.getAdapter().notifyDataSetChanged();
        if (castTabs != null && castTabs.getAdapter() != null) castTabs.getAdapter().notifyDataSetChanged();
        if (chipSource != null) {
            chipSource.setCompoundDrawablesWithIntrinsicBounds(
                    com.lateshow.app.theme.ThemeEngine.accentDotBg(requireContext()),
                    null, null, null);
        }
        if (btnPlay != null) {
            btnPlay.setBackground(accentBtnBg());
            // 按钮底随方案主色变，文字色随之自动对比（深主色给浅字，浅主色给深字）
            btnPlay.setTextColor(com.lateshow.app.theme.ThemeEngine.accentInkColor(
                    requireContext(), getColor(R.color.btnPlayInk)));
        }
        if (btnRetry != null) {
            btnRetry.setBackground(accentBtnBg());
            // btnRetry 字段声明为 View（XML 里是 TextView），同样跟随方案主色取对比文字色
            if (btnRetry instanceof TextView) {
                ((TextView) btnRetry).setTextColor(
                        com.lateshow.app.theme.ThemeEngine.accentInkColor(
                                requireContext(), getColor(R.color.btnPlayInk)));
            }
        }
        if (btnToggleDesc != null) {
            btnToggleDesc.setTextColor(
                    com.lateshow.app.theme.ThemeEngine.accentTextColor(requireContext()));
        }
        syncFavState(false);
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private void toast(String s) {
        if (getContext() != null) Toast.makeText(getContext(), s, Toast.LENGTH_SHORT).show();
    }

    /** 复制文本到剪贴板并提示（标题长按 / 简介收起时长按用） */
    private void copyText(String label, String text) {
        if (getContext() == null || text == null || text.isEmpty()) return;
        android.content.ClipboardManager cm = (android.content.ClipboardManager)
                requireContext().getSystemService(android.content.Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        cm.setPrimaryClip(android.content.ClipData.newPlainText(label, text));
        toast(label + "已复制");
    }
}
