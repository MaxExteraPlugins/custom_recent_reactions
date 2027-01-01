package com.exteraplugins.custom_recent_reactions;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.BackDrawable;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.Reactions.BackSpaceButtonView;
import org.telegram.ui.Components.Reactions.CustomReactionEditText;
import org.telegram.ui.Components.Reactions.ReactionsLayoutInBubble;
import org.telegram.ui.Components.Reactions.ReactionsUtils;
import org.telegram.ui.Components.ReactionsContainerLayout;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.SelectAnimatedEmojiDialog;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Custom Recent Reactions — native (DEX) part.
 *
 * All hot-path work lives here on purpose: the hooks never cross the Python
 * bridge, which is what caused freezes in the pure-Python version. The Python
 * side only owns the settings UI and pushes config through pyUpdateConfig().
 */
public class Main {

    private static final String TAG = "CustomRecentReactions";
    private static final String PREFS = "custom_recent_reactions_prefs";
    private static final String PROP_ACTIVE = "exteraplugins.crr.active";
    private static final long LIST_TTL_MS = 60_000L;

    private static final String[] DEFAULT_EMOJI = {
            "\uD83D\uDC4D", "\uD83D\uDC4E", "\u2764", "\uD83D\uDD25", "\uD83E\uDD73", "\uD83D\uDE31", "\uD83D\uDE22"
    };

    // animated emoji cache types (inlined by R8 in the app, so raw ints)
    private static final int EMOJI_CACHE_PREVIEW = 4;
    private static final int EMOJI_CACHE_DEFAULT = 0;

    // ------------------------------------------------------------------
    // config snapshot (volatile, replaced atomically by pyUpdateConfig)
    // ------------------------------------------------------------------
    private static volatile boolean cfgEnabled = true;
    private static volatile boolean cfgExtraRow = false;
    private static volatile boolean cfgShowStandard = true;
    private static volatile List<String> cfgItems; // null = not loaded yet
    private static volatile int cfgGen; // bumped on every config change

    // ------------------------------------------------------------------
    // caches
    // ------------------------------------------------------------------
    private static final Object buildLock = new Object();
    private static ArrayList<Object> builtList;
    private static int builtGen = -1;
    private static int builtAccount = -1;
    private static boolean builtHadAvailable;

    private static List<String> stdEmojiCache;
    private static long stdEmojiCacheAt;
    private static int stdEmojiCacheAccount = -1;
    private static HashSet<String> availableSetCache;
    private static long availableSetCacheAt;
    private static int availableSetCacheAccount = -1;

    // ------------------------------------------------------------------
    // hooks / lifecycle
    // ------------------------------------------------------------------
    private static final HashSet<XC_MethodHook.Unhook> hooks = new HashSet<>();
    private static volatile boolean loaded;
    private static Handler mainHandler;

    // reflection, resolved once
    private static Field fType;
    private static Field fAllReactionsAvailable;
    private static Field fHitLimit;
    private static Field fCurrentAccount;
    private static Field fGlassBg;
    private static Field fCustomContainer;
    private static Field fPlusIcon;
    private static Field fBgPaint;
    private static Field fRectField;
    private static Field fReactionsWindow;
    private static Field fSkipDraw;
    private static Constructor<?> cHolderView;
    private static Constructor<?> cInternalImageView;
    private static Method mSetReaction;
    private static boolean mSetReactionIsStatic;
    private static Method mSetRecentReactions;
    private static Method mSetSelectedReactions;
    private static Method mShowCustomDialog;
    private static Class<?> holderViewClass;
    private static Field fHolderCurrentReaction;
    private static Field fHolderPressedBackup;
    private static Method mPlay;
    private static Class<?> visibleReactionClass;
    private static Method mVrFromCustomEmoji;
    private static Method mVrFromEmojicon;
    private static Field fVrIsStar;
    private static Field fVrDocumentId;
    private static Field fVrEmojicon;
    private static Method mOnReactionClicked;

    // ElevatedMessageMenuDialog support (exteraGram 13.4+ "Lift message" menu)
    private static Class<?> elevatedReactionsHostClass;
    private static Field fElevatedHostDialog;
    private static Field fElevatedReactionsView;
    private static Field fElevatedLayoutInput;
    private static Field fElevatedInputReactionsHeight;
    private static Method mElevatedRequestReflow;

    // extra-row state per panel (weak: panels are short-lived views)
    private static final Map<ReactionsContainerLayout, ExtraRowState> extraStates = new WeakHashMap<>();
    // panels being dismissed: extra-row work must stop immediately so the
    // collapse animation does not flash the second row back in
    private static final Map<ReactionsContainerLayout, Long> closingPanels = new WeakHashMap<>();
    private static final long CLOSING_WINDOW_MS = 800L;
    // cheap guard for the global hooks: true only while an extra-row panel lives
    private static volatile boolean anyExtraRowActive;

    private static final class ExtraRowState {
        boolean pending;
        String keys;
        int savedBgAlpha = 255;
        boolean alphaSaved;
        int targetRclHeight;
        int targetRvHeight;
        int bottomPad;
        int btnHeight;
        int cellWidth;
        int rvTop;
        LinearLayout row2;
        View x8;
        View plus2;
    }

    // ==================================================================
    // lifecycle
    // ==================================================================

    public static void load() {
        if (loaded) {
            return;
        }
        // guards against a second copy loaded from another classloader
        // (engine auto-load + python manual load)
        if ("1".equals(System.getProperty(PROP_ACTIVE))) {
            loaded = true;
            return;
        }
        try {
            System.setProperty(PROP_ACTIVE, "1");
        } catch (Throwable ignore) {
        }
        loaded = true;
        mainHandler = new Handler(Looper.getMainLooper());
        readPrefsIntoConfig();
        initReflection();
        installHooks();
        log("native module loaded");
    }

    public static void load(Context context) {
        load();
    }

    public static void unload() {
        ReactionsContainerLayout[] live;
        synchronized (extraStates) {
            live = extraStates.keySet().toArray(new ReactionsContainerLayout[0]);
        }
        for (ReactionsContainerLayout rcl : live) {
            ExtraRowState st;
            synchronized (extraStates) {
                st = extraStates.get(rcl);
            }
            if (st != null && rcl != null) {
                teardownExtraRow(rcl, st);
            }
        }
        synchronized (hooks) {
            for (XC_MethodHook.Unhook u : hooks) {
                try {
                    u.unhook();
                } catch (Throwable ignore) {
                }
            }
            hooks.clear();
        }
        synchronized (extraStates) {
            extraStates.clear();
        }
        synchronized (closingPanels) {
            closingPanels.clear();
        }
        anyExtraRowActive = false;
        try {
            System.clearProperty(PROP_ACTIVE);
        } catch (Throwable ignore) {
        }
        loaded = false;
    }

    /** Engine callback (when settings may have changed). */
    public static void pyFlushConfig() {
        readPrefsIntoConfig();
    }

    public static void pyFlushConfigFull() {
        pyFlushConfig();
    }

    // ==================================================================
    // config
    // ==================================================================

    private static SharedPreferences prefs() {
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null) {
                return ctx.getSharedPreferences(PREFS, 0);
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    private static void readPrefsIntoConfig() {
        SharedPreferences p = prefs();
        if (p == null) {
            return;
        }
        boolean enabled = p.getBoolean("enabled", true);
        boolean extra = p.getBoolean("extra_row", false);
        boolean showStd = p.getBoolean("show_standard", true);
        ArrayList<String> items = new ArrayList<>();
        try {
            String raw = p.getString("reactions", null);
            if (raw != null && !raw.trim().isEmpty()) {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    String s = arr.optString(i);
                    if (s != null && !s.trim().isEmpty()) {
                        items.add(s.trim());
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        if (items.isEmpty()) {
            for (String e : DEFAULT_EMOJI) {
                items.add("e:" + e);
            }
        }
        cfgEnabled = enabled;
        cfgExtraRow = extra;
        cfgShowStandard = showStd;
        cfgItems = items;
        cfgGen++;
    }

    /**
     * Python pushes a fresh config:
     * {"enabled":bool,"extra_row":bool,"show_standard":bool,"reactions":[...]}
     */
    public static void pyUpdateConfig(String json) {
        try {
            JSONObject o = new JSONObject(json);
            cfgEnabled = o.optBoolean("enabled", true);
            cfgExtraRow = o.optBoolean("extra_row", false);
            cfgShowStandard = o.optBoolean("show_standard", true);
            ArrayList<String> items = new ArrayList<>();
            JSONArray arr = o.optJSONArray("reactions");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String s = arr.optString(i);
                    if (s != null && !s.trim().isEmpty()) {
                        items.add(s.trim());
                    }
                }
            }
            if (items.isEmpty()) {
                for (String e : DEFAULT_EMOJI) {
                    items.add("e:" + e);
                }
            }
            cfgItems = items;
            cfgGen++;
        } catch (Throwable t) {
            readPrefsIntoConfig();
        }
    }

    private static void saveReactionsToPrefs(List<String> items) {
        SharedPreferences p = prefs();
        if (p == null || items == null) {
            return;
        }
        try {
            JSONArray arr = new JSONArray(items);
            p.edit().putString("reactions", arr.toString()).apply();
        } catch (Throwable ignore) {
        }
    }

    // ==================================================================
    // reactions list building (fully cached, no allocation on hit)
    // ==================================================================

    private static HashSet<String> availableEmoticons(int account) {
        long now = System.currentTimeMillis();
        HashSet<String> cached = availableSetCache;
        if (cached != null && availableSetCacheAccount == account && now - availableSetCacheAt < LIST_TTL_MS) {
            return cached;
        }
        HashSet<String> out = new HashSet<>();
        try {
            List<?> rl = MediaDataController.getInstance(account).getEnabledReactionsList();
            if (rl != null) {
                for (Object r : rl) {
                    String rx = getStrFieldCompat(r, "reaction");
                    if (r != null && rx != null) {
                        out.add(rx);
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        if (!out.isEmpty()) {
            availableSetCache = out;
            availableSetCacheAccount = account;
            availableSetCacheAt = now;
        }
        return out;
    }

    private static List<String> standardEmojis(int account) {
        long now = System.currentTimeMillis();
        List<String> cached = stdEmojiCache;
        if (cached != null && stdEmojiCacheAccount == account && now - stdEmojiCacheAt < LIST_TTL_MS) {
            return cached;
        }
        ArrayList<String> out = new ArrayList<>();
        try {
            List<?> rl = MediaDataController.getInstance(account).getEnabledReactionsList();
            if (rl != null) {
                for (Object r : rl) {
                    String rx = getStrFieldCompat(r, "reaction");
                    if (r != null && !getBoolFieldCompat(r, "premium") && rx != null && !out.contains(rx)) {
                        out.add(rx);
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        if (!out.isEmpty()) {
            stdEmojiCache = out;
            stdEmojiCacheAccount = account;
            stdEmojiCacheAt = now;
        }
        return out;
    }

    private static String matchEmoticon(String input, int account) {
        HashSet<String> available = availableEmoticons(account);
        if (available.contains(input)) {
            return input;
        }
        String stripped = input.replace("\uFE0F", "");
        for (String a : available) {
            if (a.equals(stripped) || a.replace("\uFE0F", "").equals(stripped)) {
                return a;
            }
        }
        return input;
    }

    private static ArrayList<Object> buildReactionsList(int account) {
        List<String> items = cfgItems;
        if (items == null) {
            readPrefsIntoConfig();
            items = cfgItems;
            if (items == null) {
                return null;
            }
        }
        int gen = cfgGen;
        boolean hasAvailable = !availableEmoticons(account).isEmpty();
        synchronized (buildLock) {
            if (builtList != null && builtGen == gen && builtAccount == account
                    && (builtHadAvailable || !hasAvailable)) {
                return builtList;
            }
        }
        ArrayList<Object> out = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            String item = items.get(i);
            if (item == null || item.trim().isEmpty()) {
                continue;
            }
            item = item.trim();
            Object vr;
            String key;
            if (item.startsWith("doc:")) {
                try {
                    long docId = Long.parseLong(item.substring(4).trim());
                    vr = vrFromCustomEmoji(docId);
                    key = "d:" + docId;
                } catch (Throwable t) {
                    continue;
                }
            } else {
                String emoji = item;
                if (emoji.startsWith("e:")) {
                    emoji = emoji.substring(2).trim();
                }
                if (emoji.isEmpty()) {
                    continue;
                }
                // Match against server TL_availableReaction strings before stripping FE0F
                // so reactions that require FE0F on the server keep their exact emoticon.
                String matched = matchEmoticon(emoji, account);
                vr = vrFromEmojicon(matched);
                key = "e:" + matched.replace("\uFE0F", "");
            }
            if (vr != null && seen.add(key)) {
                out.add(vr);
            }
        }
        if (cfgShowStandard) {
            List<String> std = standardEmojis(account);
            for (int i = 0; i < std.size(); i++) {
                String se = std.get(i);
                if (se == null || se.isEmpty()) {
                    continue;
                }
                String seNorm = se.replace("\uFE0F", "");
                if (seNorm.isEmpty()) {
                    continue;
                }
                String normKey = "e:" + seNorm;
                if (seen.contains(normKey)) {
                    continue;
                }
                Object vr = vrFromEmojicon(se);
                if (vr != null && seen.add(normKey)) {
                    out.add(vr);
                }
            }
        }
        ArrayList<Object> result = out.isEmpty() ? null : out;
        synchronized (buildLock) {
            builtList = result;
            builtGen = gen;
            builtAccount = account;
            builtHadAvailable = hasAvailable;
        }
        return result;
    }

    // ==================================================================
    // reflection setup
    // ==================================================================

    private static void initReflection() {
        fType = resolveField("type");
        fAllReactionsAvailable = resolveField("allReactionsAvailable");
        fHitLimit = resolveField("hitLimit");
        fCurrentAccount = resolveField("currentAccount");
        fGlassBg = resolveField("glassBackground");
        fCustomContainer = resolveField("customReactionsContainer");
        fPlusIcon = resolveField("customEmojiReactionsIconView");
        fBgPaint = resolveField("bgPaint");
        fRectField = resolveField("rect");
        fReactionsWindow = resolveField("reactionsWindow");
        fSkipDraw = resolveField("skipDraw");
        try {
            visibleReactionClass = Class.forName(
                    "org.telegram.ui.Components.Reactions.ReactionsLayoutInBubble$VisibleReaction");
            try {
                mVrFromCustomEmoji = visibleReactionClass.getMethod("fromCustomEmoji", Long.class);
            } catch (Throwable t) {
                mVrFromCustomEmoji = visibleReactionClass.getMethod("fromCustomEmoji", Long.TYPE);
            }
            mVrFromEmojicon = visibleReactionClass.getMethod("fromEmojicon", String.class);
            fVrIsStar = visibleReactionClass.getField("isStar");
            fVrDocumentId = visibleReactionClass.getField("documentId");
            fVrEmojicon = visibleReactionClass.getField("emojicon");
        } catch (Throwable t) {
            log("initReflection VisibleReaction: " + t);
            visibleReactionClass = null;
        }
        try {
            if (visibleReactionClass != null) {
                mOnReactionClicked = ReactionsContainerLayout.class.getMethod(
                        "onReactionClicked", View.class, visibleReactionClass, Boolean.TYPE);
                mOnReactionClicked.setAccessible(true);
            }
        } catch (Throwable ignore) {
            mOnReactionClicked = null;
        }
        try {
            holderViewClass = Class.forName("org.telegram.ui.Components.ReactionsContainerLayout$ReactionHolderView");
            cHolderView = holderViewClass.getDeclaredConstructor(
                    ReactionsContainerLayout.class, Context.class, Boolean.TYPE);
            cHolderView.setAccessible(true);
            fHolderCurrentReaction = holderViewClass.getDeclaredField("currentReaction");
            fHolderCurrentReaction.setAccessible(true);
            fHolderPressedBackup = holderViewClass.getDeclaredField("pressedBackupImageView");
            fHolderPressedBackup.setAccessible(true);
            if (visibleReactionClass != null) {
                try {
                    mSetReaction = holderViewClass.getDeclaredMethod("setReaction",
                            visibleReactionClass, Integer.TYPE);
                    mSetReaction.setAccessible(true);
                    mSetReactionIsStatic = false;
                } catch (Throwable t) {
                    mSetReaction = holderViewClass.getMethod("-$$Nest$msetReaction", holderViewClass,
                            visibleReactionClass, Integer.TYPE);
                    mSetReaction.setAccessible(true);
                    mSetReactionIsStatic = true;
                }
            }
            try {
                mPlay = holderViewClass.getMethod("play", Integer.TYPE);
                mPlay.setAccessible(true);
            } catch (Throwable ignore) {
                mPlay = null;
            }
        } catch (Throwable ignore) {
            holderViewClass = null;
            cHolderView = null;
            fHolderCurrentReaction = null;
            mSetReaction = null;
            mPlay = null;
        }
        try {
            Class<?> iiv = Class.forName("org.telegram.ui.Components.ReactionsContainerLayout$InternalImageView");
            cInternalImageView = iiv.getDeclaredConstructor(ReactionsContainerLayout.class, Context.class);
            cInternalImageView.setAccessible(true);
        } catch (Throwable ignore) {
            cInternalImageView = null;
        }
        try {
            mShowCustomDialog = ReactionsContainerLayout.class.getDeclaredMethod("showCustomEmojiReactionDialog");
            mShowCustomDialog.setAccessible(true);
        } catch (Throwable ignore) {
            mShowCustomDialog = null;
        }
        try {
            mSetRecentReactions = SelectAnimatedEmojiDialog.class.getMethod("setRecentReactions", List.class);
        } catch (Throwable ignore) {
            mSetRecentReactions = null;
        }
        try {
            mSetSelectedReactions = SelectAnimatedEmojiDialog.class.getMethod("setSelectedReactions", HashSet.class);
        } catch (Throwable ignore) {
            mSetSelectedReactions = null;
        }
    }

    private static void invokeSetReaction(View holder, Object vr, int pos) throws Throwable {
        if (mSetReaction == null || holder == null) {
            return;
        }
        if (mSetReactionIsStatic) {
            mSetReaction.invoke(null, holder, vr, Integer.valueOf(pos));
        } else {
            mSetReaction.invoke(holder, vr, Integer.valueOf(pos));
        }
    }

    private static void startHolderAnimation(View holder, int delay) {
        if (holder == null || mPlay == null) {
            return;
        }
        try {
            mPlay.invoke(holder, Integer.valueOf(delay));
        } catch (Throwable ignore) {
        }
    }

    private static boolean isSkipDraw(ReactionsContainerLayout rcl) {
        if (fSkipDraw == null || rcl == null) {
            return false;
        }
        try {
            return fSkipDraw.getBoolean(rcl);
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static Field resolveField(String name) {
        try {
            Field f = ReactionsContainerLayout.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static Object getField(Field f, Object target) {
        if (f == null) {
            return null;
        }
        try {
            return f.get(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int panelType(Object rcl) {
        if (fType == null) {
            return 0;
        }
        try {
            return fType.getInt(rcl);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static boolean isAllReactionsAvailable(ReactionsContainerLayout rcl) {
        if (fAllReactionsAvailable == null || rcl == null) {
            return true;
        }
        try {
            return fAllReactionsAvailable.getBoolean(rcl);
        } catch (Throwable t) {
            return true;
        }
    }

    private static boolean isHitLimit(ReactionsContainerLayout rcl) {
        if (fHitLimit == null || rcl == null) {
            return false;
        }
        try {
            return fHitLimit.getBoolean(rcl);
        } catch (Throwable t) {
            return false;
        }
    }

    private static int getCurrentAccount(ReactionsContainerLayout rcl) {
        if (fCurrentAccount != null && rcl != null) {
            try {
                return fCurrentAccount.getInt(rcl);
            } catch (Throwable ignore) {
            }
        }
        try {
            return UserConfig.selectedAccount;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static boolean canOverridePanel(ReactionsContainerLayout rcl) {
        return rcl != null
                && panelType(rcl) == 0
                && !rcl.channelReactions
                && !isHitLimit(rcl)
                && isAllReactionsAvailable(rcl);
    }

    private static boolean isExtraRowTarget(ReactionsContainerLayout rcl) {
        if (!anyExtraRowActive || rcl == null) {
            return false;
        }
        synchronized (extraStates) {
            ExtraRowState st = extraStates.get(rcl);
            return st != null && st.keys != null;
        }
    }

    // ==================================================================
    // hooks
    // ==================================================================

    private static void installHooks() {
        hookSetVisibleReactionsList();
        hookDispatchDraw();
        hookWindowContainerDraw();
        hookSetCustomEmojiEnterProgress();
        hookElevatedMessageMenu();
        hookMessageMenuPreviewCell();
    }

    private static boolean isPanelClosing(ReactionsContainerLayout rcl) {
        return false;
    }

    private static void hookSetVisibleReactionsList() {
        try {
            Set<XC_MethodHook.Unhook> s = XposedBridge.hookAllMethods(
                    ReactionsContainerLayout.class, "setVisibleReactionsList", new XC_MethodHook() {
                        @Override
                        public void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!cfgEnabled || param.thisObject == null || param.args == null
                                        || param.args.length == 0 || !(param.args[0] instanceof List)) {
                                    return;
                                }
                                ReactionsContainerLayout rcl = (ReactionsContainerLayout) param.thisObject;
                                if (!canOverridePanel(rcl)) {
                                    return;
                                }
                                int account = getCurrentAccount(rcl);
                                List<Object> list = buildReactionsList(account);
                                if (list != null && !list.isEmpty()) {
                                    ArrayList<Object> replaced = new ArrayList<>(list.size() + 1);
                                    List<?> orig = (List<?>) param.args[0];
                                    for (int i = 0; i < orig.size(); i++) {
                                        Object o = orig.get(i);
                                        if (vrIsStar(o)) {
                                            replaced.add(o);
                                            break;
                                        }
                                    }
                                    replaced.addAll(list);
                                    param.args[0] = replaced;
                                }
                            } catch (Throwable t) {
                                log("setList: " + t);
                            }
                        }

                        @Override
                        public void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (param.thisObject == null || param.args == null
                                        || param.args.length == 0 || !(param.args[0] instanceof List)) {
                                    return;
                                }
                                ReactionsContainerLayout rcl = (ReactionsContainerLayout) param.thisObject;
                                if (!canOverridePanel(rcl)) {
                                    if (isExtraRowTarget(rcl)) {
                                        ExtraRowState st;
                                        synchronized (extraStates) {
                                            st = extraStates.get(rcl);
                                        }
                                        if (st != null) {
                                            teardownExtraRow(rcl, st);
                                        }
                                    }
                                    return;
                                }
                                // tear down a stale extra row if the mode got switched off
                                if (!cfgExtraRow || !cfgEnabled) {
                                    if (isExtraRowTarget(rcl)) {
                                        ExtraRowState st;
                                        synchronized (extraStates) {
                                            st = extraStates.get(rcl);
                                        }
                                        if (st != null) {
                                            teardownExtraRow(rcl, st);
                                        }
                                    }
                                    return;
                                }
                                List<?> full = (List<?>) param.args[0];
                                if (full.size() <= 7) {
                                    return;
                                }
                                try {
                                    if (!rcl.showCustomEmojiReaction()) {
                                        return;
                                    }
                                } catch (Throwable ignore) {
                                }
                                scheduleExtraRow(rcl, full);
                            } catch (Throwable t) {
                                log("extra: " + t);
                            }
                        }
                    });
            if (s != null) {
                hooks.addAll(s);
            }
        } catch (Throwable t) {
            log("hook setVisibleReactionsList failed: " + t);
        }
    }

    private static void hookDispatchDraw() {
        try {
            Set<XC_MethodHook.Unhook> s = XposedBridge.hookAllMethods(
                    ReactionsContainerLayout.class, "dispatchDraw", new XC_MethodHook() {
                        @Override
                        public void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (!anyExtraRowActive) {
                                    return;
                                }
                                ReactionsContainerLayout rcl = (ReactionsContainerLayout) param.thisObject;
                                if (rcl == null || !isExtraRowTarget(rcl)) {
                                    return;
                                }
                                ExtraRowState st;
                                synchronized (extraStates) {
                                    st = extraStates.get(rcl);
                                }
                                if (st == null) {
                                    return;
                                }
                                hideNativeNext(rcl);
                                boolean isSkip = isSkipDraw(rcl);
                                Object win = getField(fReactionsWindow, rcl);
                                if (isSkip && win != null) {
                                    return;
                                }
                                // hide the native "+" container while our row owns the plus
                                Object crc = getField(fCustomContainer, rcl);
                                if (crc instanceof View && st.keys != null) {
                                    ((View) crc).setVisibility(View.INVISIBLE);
                                }
                            } catch (Throwable ignore) {
                            }
                        }

                        @Override
                        public void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!anyExtraRowActive) {
                                    return;
                                }
                                ReactionsContainerLayout rcl = (ReactionsContainerLayout) param.thisObject;
                                if (rcl == null) {
                                    return;
                                }
                                hideNativeNext(rcl);
                                boolean isSkip = isSkipDraw(rcl);
                                Object win = getField(fReactionsWindow, rcl);
                                if (isSkip && win != null) {
                                    return;
                                }
                                ExtraRowState st = null;
                                synchronized (extraStates) {
                                    st = extraStates.get(rcl);
                                }
                                boolean target = st != null && st.keys != null;
                                if (target) {
                                    syncExtraRow(rcl, st);
                                    View row2 = st.row2;
                                    if (row2 != null && row2.getAlpha() != 1f) {
                                        row2.setAlpha(1f);
                                    }
                                    View x8 = st.x8;
                                    if (x8 != null && x8.getAlpha() != 1f) {
                                        x8.setAlpha(1f);
                                    }
                                    View plus2 = st.plus2;
                                    if (plus2 != null && plus2.getVisibility() != View.VISIBLE) {
                                        plus2.setVisibility(View.VISIBLE);
                                    }
                                }
                            } catch (Throwable ignore) {
                            }
                        }
                    });
            if (s != null) {
                hooks.addAll(s);
            }
        } catch (Throwable t) {
            log("hook dispatchDraw failed: " + t);
        }
    }

    private static void hookSetCustomEmojiEnterProgress() {
        try {
            Set<XC_MethodHook.Unhook> s = XposedBridge.hookAllMethods(
                    ReactionsContainerLayout.class, "setCustomEmojiEnterProgress", new XC_MethodHook() {
                        @Override
                        public void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!anyExtraRowActive || param.thisObject == null || param.args == null || param.args.length == 0) {
                                    return;
                                }
                                ReactionsContainerLayout rcl = (ReactionsContainerLayout) param.thisObject;
                                ExtraRowState st;
                                synchronized (extraStates) {
                                    st = extraStates.get(rcl);
                                }
                                if (st == null || st.keys == null) {
                                    return;
                                }
                                float progress = (Float) param.args[0];
                                float alpha = 1f - progress;
                                if (alpha < 0f) {
                                    alpha = 0f;
                                } else if (alpha > 1f) {
                                    alpha = 1f;
                                }
                                View row2 = st.row2;
                                if (row2 != null && row2.getAlpha() != alpha) {
                                    row2.setAlpha(alpha);
                                }
                                View x8 = st.x8;
                                if (x8 != null && x8.getAlpha() != alpha) {
                                    x8.setAlpha(alpha);
                                }
                            } catch (Throwable ignore) {
                            }
                        }
                    });
            if (s != null) {
                hooks.addAll(s);
            }
        } catch (Throwable t) {
            log("hook setCustomEmojiEnterProgress failed: " + t);
        }
    }

    private static void hookElevatedMessageMenu() {
        try {
            Class<?> dialogClass = Class.forName(
                    "com.exteragram.messenger.messagemenu.ui.ElevatedMessageMenuDialog");
            elevatedReactionsHostClass = Class.forName(
                    "com.exteragram.messenger.messagemenu.ui.ElevatedMessageMenuDialog$ReactionsHost");
            fElevatedHostDialog = elevatedReactionsHostClass.getDeclaredField("this$0");
            fElevatedHostDialog.setAccessible(true);
            fElevatedReactionsView = dialogClass.getDeclaredField("reactionsView");
            fElevatedReactionsView.setAccessible(true);
            fElevatedLayoutInput = dialogClass.getDeclaredField("layoutInput");
            fElevatedLayoutInput.setAccessible(true);
            Class<?> inputClass = Class.forName(
                    "com.exteragram.messenger.messagemenu.ui.MessageMenuLayoutHelper$Input");
            fElevatedInputReactionsHeight = inputClass.getDeclaredField("reactionsHeight");
            fElevatedInputReactionsHeight.setAccessible(true);
            mElevatedRequestReflow = dialogClass.getMethod("requestReflow");
            mElevatedRequestReflow.setAccessible(true);

            Set<XC_MethodHook.Unhook> s = XposedBridge.hookAllMethods(
                    dialogClass, "measureReactions", new XC_MethodHook() {
                        @Override
                        public void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!anyExtraRowActive || param.thisObject == null) {
                                    return;
                                }
                                Object dialog = param.thisObject;
                                Object rvObj = fElevatedReactionsView.get(dialog);
                                if (!(rvObj instanceof ReactionsContainerLayout)) {
                                    return;
                                }
                                ReactionsContainerLayout rcl = (ReactionsContainerLayout) rvObj;
                                ExtraRowState st;
                                synchronized (extraStates) {
                                    st = extraStates.get(rcl);
                                }
                                if (st == null || st.keys == null || st.targetRclHeight <= 0) {
                                    return;
                                }
                                int targetH = st.targetRclHeight;
                                if (rcl.getMeasuredHeight() != targetH) {
                                    ViewGroup.LayoutParams lp = rcl.getLayoutParams();
                                    if (lp != null) {
                                        lp.height = targetH;
                                    }
                                    int mw = rcl.getMeasuredWidth();
                                    if (mw > 0) {
                                        rcl.measure(
                                                View.MeasureSpec.makeMeasureSpec(mw, View.MeasureSpec.EXACTLY),
                                                View.MeasureSpec.makeMeasureSpec(targetH, View.MeasureSpec.EXACTLY));
                                    }
                                }
                                Object input = fElevatedLayoutInput.get(dialog);
                                if (input != null && fElevatedInputReactionsHeight.getInt(input) != targetH) {
                                    fElevatedInputReactionsHeight.setInt(input, targetH);
                                }
                            } catch (Throwable ignore) {
                            }
                        }
                    });
            if (s != null) {
                hooks.addAll(s);
            }
        } catch (Throwable ignore) {
            // Host version does not have ElevatedMessageMenuDialog
            elevatedReactionsHostClass = null;
            fElevatedHostDialog = null;
            fElevatedReactionsView = null;
            fElevatedLayoutInput = null;
            fElevatedInputReactionsHeight = null;
            mElevatedRequestReflow = null;
        }
    }

    private static void requestElevatedReflowIfNeeded(ReactionsContainerLayout rcl) {
        if (rcl == null) {
            return;
        }
        try {
            Object parent = rcl.getParent();
            if (parent != null && previewCellClass != null && previewCellClass.isInstance(parent)) {
                ((View) parent).requestLayout();
                return;
            }
            if (elevatedReactionsHostClass == null || fElevatedHostDialog == null
                    || mElevatedRequestReflow == null) {
                return;
            }
            if (parent != null && elevatedReactionsHostClass.isInstance(parent)) {
                Object dialog = fElevatedHostDialog.get(parent);
                if (dialog != null) {
                    mElevatedRequestReflow.invoke(dialog);
                }
            }
        } catch (Throwable ignore) {
        }
    }

    private static Class<?> previewCellClass;

    private static Field findDeclaredFieldCompat(Class<?> cls, String... names) {
        if (cls == null || names == null) {
            return null;
        }
        for (String name : names) {
            try {
                Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignore) {
            }
        }
        return null;
    }

    private static void hookMessageMenuPreviewCell() {
        try {
            Class<?> cellClass = Class.forName(
                    "com.exteragram.messenger.preferences.chats.components.MessageMenuPreviewCell");
            previewCellClass = cellClass;
            final Field fReactionsView = findDeclaredFieldCompat(cellClass, "reactionsView");
            final Field fSelectedElevatedY = findDeclaredFieldCompat(cellClass, "selectedElevatedY");
            final Field fMenuTopElevated = findDeclaredFieldCompat(
                    cellClass, "menuVisualTopElevated", "menuTopElevated");
            final Field fMenuTopClassic = findDeclaredFieldCompat(
                    cellClass, "menuVisualTopClassic", "menuTopClassic");
            if (fReactionsView == null || fSelectedElevatedY == null
                    || fMenuTopElevated == null || fMenuTopClassic == null) {
                return;
            }
            final Field fReactionsScale = findDeclaredFieldCompat(cellClass, "reactionsScale");
            final Field fBackdropScene = findDeclaredFieldCompat(cellClass, "backdropScene");
            final Field fScrimOverlay = findDeclaredFieldCompat(cellClass, "scrimOverlayView");
            final Field fBlurDirty = findDeclaredFieldCompat(cellClass, "blurDirty");
            Method setMeasDim = null;
            try {
                setMeasDim = View.class.getDeclaredMethod("setMeasuredDimension", int.class, int.class);
                setMeasDim.setAccessible(true);
            } catch (Throwable ignore) {
            }
            final Method fSetMeasuredDimension = setMeasDim;

            Set<XC_MethodHook.Unhook> s = XposedBridge.hookAllMethods(
                    cellClass, "onMeasure", new XC_MethodHook() {
                        @Override
                        public void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!anyExtraRowActive || param.thisObject == null) {
                                    return;
                                }
                                Object cell = param.thisObject;
                                if (!(cell instanceof View)) {
                                    return;
                                }
                                Object rvObj = fReactionsView.get(cell);
                                if (!(rvObj instanceof ReactionsContainerLayout)) {
                                    return;
                                }
                                ReactionsContainerLayout rcl = (ReactionsContainerLayout) rvObj;
                                ExtraRowState st;
                                synchronized (extraStates) {
                                    st = extraStates.get(rcl);
                                }
                                if (st == null || st.keys == null || st.targetRclHeight <= 0) {
                                    return;
                                }
                                int rawDelta = st.btnHeight > 0
                                        ? Math.max(0, st.btnHeight - AndroidUtilities.dp(14))
                                        : Math.max(0, st.targetRclHeight - AndroidUtilities.dp(56));
                                if (rawDelta <= 0) {
                                    return;
                                }
                                float scale = 1f;
                                if (fReactionsScale != null) {
                                    try {
                                        float sc = fReactionsScale.getFloat(cell);
                                        if (sc > 0.1f && sc <= 1.0f) {
                                            scale = sc;
                                        }
                                    } catch (Throwable ignore) {
                                    }
                                }
                                int delta = Math.max(0, Math.round(rawDelta * scale));
                                if (delta <= 0) {
                                    return;
                                }
                                fSelectedElevatedY.setInt(cell, fSelectedElevatedY.getInt(cell) + delta);
                                fMenuTopElevated.setInt(cell, fMenuTopElevated.getInt(cell) + delta);
                                fMenuTopClassic.setInt(cell, fMenuTopClassic.getInt(cell) + delta);

                                View cellView = (View) cell;
                                int mw = cellView.getMeasuredWidth();
                                int mh = cellView.getMeasuredHeight() + delta;
                                if (mw > 0 && mh > 0 && fSetMeasuredDimension != null) {
                                    int wSpec = View.MeasureSpec.makeMeasureSpec(mw, View.MeasureSpec.EXACTLY);
                                    int hSpec = View.MeasureSpec.makeMeasureSpec(mh, View.MeasureSpec.EXACTLY);
                                    if (fBackdropScene != null) {
                                        Object bd = fBackdropScene.get(cell);
                                        if (bd instanceof View) {
                                            ((View) bd).measure(wSpec, hSpec);
                                        }
                                    }
                                    if (fScrimOverlay != null) {
                                        Object scv = fScrimOverlay.get(cell);
                                        if (scv instanceof View) {
                                            ((View) scv).measure(wSpec, hSpec);
                                        }
                                    }
                                    if (fBlurDirty != null) {
                                        try {
                                            fBlurDirty.setBoolean(cell, true);
                                        } catch (Throwable ignore) {
                                        }
                                    }
                                    fSetMeasuredDimension.invoke(cell, mw, mh);
                                }
                            } catch (Throwable ignore) {
                            }
                        }
                    });
            if (s != null) {
                hooks.addAll(s);
            }
        } catch (Throwable ignore) {
            // Host version does not have MessageMenuPreviewCell
        }
    }

    private static void hookWindowContainerDraw() {
        try {
            Class<?> winClass = Class.forName(
                    "org.telegram.ui.Components.Reactions.CustomEmojiReactionsWindow");
            Class<?> containerClass = Class.forName(
                    "org.telegram.ui.Components.Reactions.CustomEmojiReactionsWindow$ContainerView");
            final Field fThis0 = containerClass.getDeclaredField("this$0");
            fThis0.setAccessible(true);
            final Field fRcl = winClass.getDeclaredField("reactionsContainerLayout");
            fRcl.setAccessible(true);
            final Field fDrawingRect = winClass.getDeclaredField("drawingRect");
            fDrawingRect.setAccessible(true);
            final Field fEnterProgress = winClass.getDeclaredField("enterTransitionProgress");
            fEnterProgress.setAccessible(true);

            Set<XC_MethodHook.Unhook> sTrans = XposedBridge.hookAllMethods(
                    winClass, "createTransition", new XC_MethodHook() {
                        @Override
                        public void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object win = param.thisObject;
                                if (win == null || !anyExtraRowActive) {
                                    return;
                                }
                                ReactionsContainerLayout rcl = (ReactionsContainerLayout) fRcl.get(win);
                                if (rcl != null && isExtraRowTarget(rcl)) {
                                    hideNativeNext(rcl);
                                }
                            } catch (Throwable ignore) {
                            }
                        }
                    });
            if (sTrans != null) {
                hooks.addAll(sTrans);
            }

            Set<XC_MethodHook.Unhook> sDraw = XposedBridge.hookAllMethods(
                    containerClass, "dispatchDraw", new XC_MethodHook() {
                        @Override
                        public void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!anyExtraRowActive) {
                                    return;
                                }
                                Object container = param.thisObject;
                                Canvas canvas = (Canvas) param.args[0];
                                if (container == null || canvas == null) {
                                    return;
                                }
                                Object win = fThis0.get(container);
                                if (win == null) {
                                    return;
                                }
                                ReactionsContainerLayout rcl = (ReactionsContainerLayout) fRcl.get(win);
                                ExtraRowState st;
                                synchronized (extraStates) {
                                    st = extraStates.get(rcl);
                                }
                                if (st == null || st.keys == null) {
                                    return;
                                }
                                float progress = fEnterProgress.getFloat(win);
                                float alpha = 1f - progress;
                                if (alpha <= 0.01f) {
                                    return;
                                }
                                if (alpha > 1f) {
                                    alpha = 1f;
                                }
                                RectF dRect = (RectF) fDrawingRect.get(win);
                                if (dRect == null) {
                                    return;
                                }
                                View row2 = st.row2;
                                View x8 = st.x8;
                                RectF rectBounds = (RectF) getField(fRectField, rcl);
                                float rclLeft = rectBounds != null ? rectBounds.left : rcl.getPaddingLeft();
                                float rclTop = rectBounds != null ? rectBounds.top : rcl.getPaddingTop();
                                float rclBottom = rectBounds != null ? rectBounds.bottom : rcl.getHeight();

                                int sc = canvas.save();
                                canvas.clipRect(dRect);
                                if (row2 != null && row2.getWidth() > 0 && row2.getHeight() > 0) {
                                    float x = dRect.left + (row2.getLeft() - rclLeft);
                                    float y = dRect.bottom - (rclBottom - row2.getTop());
                                    if (row2.getAlpha() != alpha) {
                                        row2.setAlpha(alpha);
                                    }
                                    int sc2 = canvas.save();
                                    canvas.translate(x, y);
                                    row2.draw(canvas);
                                    canvas.restoreToCount(sc2);
                                }
                                if (x8 != null && x8.getWidth() > 0 && x8.getHeight() > 0) {
                                    float x8X = dRect.left + (x8.getLeft() - rclLeft);
                                    float x8Y = dRect.top + (x8.getTop() - rclTop);
                                    if (x8.getAlpha() != alpha) {
                                        x8.setAlpha(alpha);
                                    }
                                    int sc2 = canvas.save();
                                    canvas.translate(x8X, x8Y);
                                    x8.draw(canvas);
                                    canvas.restoreToCount(sc2);
                                }
                                canvas.restoreToCount(sc);
                            } catch (Throwable ignore) {
                            }
                        }
                    });
            if (sDraw != null) {
                hooks.addAll(sDraw);
            }
        } catch (Throwable t) {
            log("hookWindowContainerDraw failed: " + t);
        }
    }

    // ==================================================================
    // extra row ("one more row" mode, up to 14 reactions)
    // ==================================================================

    private static boolean isVr(Object o) {
        return o != null && visibleReactionClass != null && visibleReactionClass.isInstance(o);
    }

    private static Object vrFromCustomEmoji(long docId) {
        if (mVrFromCustomEmoji == null) {
            return null;
        }
        try {
            return mVrFromCustomEmoji.invoke(null, Long.valueOf(docId));
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object vrFromEmojicon(String emojicon) {
        if (mVrFromEmojicon == null || emojicon == null) {
            return null;
        }
        try {
            return mVrFromEmojicon.invoke(null, emojicon);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean vrIsStar(Object vr) {
        if (vr == null || fVrIsStar == null) {
            return false;
        }
        try {
            return fVrIsStar.getBoolean(vr);
        } catch (Throwable t) {
            return false;
        }
    }

    private static long vrDocumentId(Object vr) {
        if (vr == null || fVrDocumentId == null) {
            return 0L;
        }
        try {
            return fVrDocumentId.getLong(vr);
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static String vrEmojicon(Object vr) {
        if (vr == null || fVrEmojicon == null) {
            return null;
        }
        try {
            Object v = fVrEmojicon.get(vr);
            return v != null ? v.toString() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void invokeOnReactionClicked(ReactionsContainerLayout rcl, View v, Object vr, boolean longPress) {
        if (rcl == null || mOnReactionClicked == null || !isVr(vr)) {
            return;
        }
        try {
            mOnReactionClicked.invoke(rcl, v, vr, Boolean.valueOf(longPress));
        } catch (Throwable ignore) {
        }
    }

    private static String vrKeys(List<Object> vrs) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < vrs.size(); i++) {
            Object vr = vrs.get(i);
            String em = vrEmojicon(vr);
            if (vr != null && em != null) {
                sb.append('e').append(em).append('|');
            } else if (vr != null) {
                sb.append('d').append(vrDocumentId(vr)).append('|');
            }
        }
        return sb.toString();
    }

    private static String vrKeysOfRow(ViewGroup row) {
        if (row == null || fHolderCurrentReaction == null) {
            return "";
        }
        try {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < row.getChildCount(); i++) {
                View c = row.getChildAt(i);
                if (c != null && holderViewClass.isInstance(c)) {
                    Object r = fHolderCurrentReaction.get(c);
                    if (isVr(r)) {
                        String em = vrEmojicon(r);
                        if (em != null) {
                            sb.append('e').append(em).append('|');
                        } else {
                            sb.append('d').append(vrDocumentId(r)).append('|');
                        }
                    }
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void scheduleExtraRow(ReactionsContainerLayout rcl, List<?> full) {
        if (isPanelClosing(rcl)) {
            return; // panel is dismissing — do not flash the second row back
        }
        int n = Math.min(full.size(), 15);
        if (n <= 7) {
            return;
        }
        final ArrayList<Object> items = new ArrayList<>(n - 8);
        for (int i = 8; i < n; i++) {
            Object o = full.get(i);
            if (isVr(o)) {
                items.add(o);
            }
        }
        final Object vr8 = isVr(full.get(7)) ? full.get(7) : null;

        final ExtraRowState st;
        synchronized (extraStates) {
            ExtraRowState s = extraStates.get(rcl);
            if (s == null) {
                s = new ExtraRowState();
                extraStates.put(rcl, s);
            }
            if (extraStates.size() > 24) {
                Iterator<Map.Entry<ReactionsContainerLayout, ExtraRowState>> it =
                        extraStates.entrySet().iterator();
                while (it.hasNext() && extraStates.size() > 12) {
                    Map.Entry<ReactionsContainerLayout, ExtraRowState> e = it.next();
                    if (e.getKey() == null || !e.getKey().isAttachedToWindow()) {
                        it.remove();
                    }
                }
            }
            st = s;
            st.pending = true;
            st.keys = vrKeys(items);
        }
        anyExtraRowActive = true;
        if (mainHandler == null) {
            mainHandler = new Handler(Looper.getMainLooper());
        }
        final ReactionsContainerLayout panel = rcl;
        panel.post(new Runnable() {
            @Override
            public void run() {
                finishExtraRow(panel, items, vr8, 0);
            }
        });
    }

    private static void finishExtraRow(final ReactionsContainerLayout rcl,
                                       final ArrayList<Object> items,
                                       final Object vr8,
                                       final int tries) {
        try {
            ExtraRowState st;
            synchronized (extraStates) {
                st = extraStates.get(rcl);
            }
            if (st == null) {
                return;
            }
            if (isPanelClosing(rcl)) {
                synchronized (extraStates) {
                    extraStates.remove(rcl);
                }
                return;
            }
            if (!rcl.isAttachedToWindow()) {
                st.pending = false;
                return;
            }
            ViewGroup rv = rcl.recyclerListView;
            if (rv == null) {
                st.pending = false;
                return;
            }
            if (rcl.getPullingLeftProgress() > 0f) {
                if (tries < 10) {
                    repostExtra(rcl, items, vr8, tries);
                }
                return;
            }
            if (items.isEmpty()) {
                teardownExtraRow(rcl, st);
                return;
            }
            int rowH = rv.getMeasuredHeight();
            int hCur = rcl.getMeasuredHeight();
            View btn = rv.getChildCount() > 0 ? rv.getChildAt(0) : null;
            int btnH = (btn != null && btn.getHeight() > 0) ? btn.getHeight() : rowH;
            int cellW = AndroidUtilities.dp(36);
            if (rowH <= 0 || hCur <= 0 || btnH <= 0
                    || btnH > AndroidUtilities.dp(90) || hCur > AndroidUtilities.dp(800)) {
                if (tries < 10) {
                    repostExtra(rcl, items, vr8, tries);
                }
                return;
            }
            LinearLayout prev = st.row2;
            if (prev == null) {
                View found = rcl.findViewWithTag("crr_row2");
                if (found instanceof LinearLayout) {
                    prev = (LinearLayout) found;
                    st.row2 = prev;
                }
            }
            if (prev != null && st.keys != null && !st.keys.equals(vrKeysOfRow(prev))) {
                try {
                    rcl.removeView(prev);
                } catch (Throwable ignore) {
                }
                st.row2 = null;
                st.plus2 = null;
                View x8old = st.x8 != null ? st.x8 : rcl.findViewWithTag("crr_x8");
                if (x8old != null) {
                    try {
                        rcl.removeView(x8old);
                    } catch (Throwable ignore) {
                    }
                }
                st.x8 = null;
                prev = null;
            }
            if (prev == null && cHolderView != null && mSetReaction != null) {
                LinearLayout row2 = createRow2(rcl, items, cellW, btnH);
                if (row2 != null) {
                    st.row2 = row2;
                    rcl.addView(row2, new FrameLayout.LayoutParams(-2, btnH, Gravity.BOTTOM));
                    for (int i = 0; i < row2.getChildCount(); i++) {
                        View child = row2.getChildAt(i);
                        if (child != null && holderViewClass != null && holderViewClass.isInstance(child)) {
                            startHolderAnimation(child, (i + 1) * 30);
                        }
                    }
                    final LinearLayout fRow2 = row2;
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (fRow2 != null) {
                                for (int i = 0; i < fRow2.getChildCount(); i++) {
                                    View child = fRow2.getChildAt(i);
                                    if (child != null && holderViewClass != null && holderViewClass.isInstance(child)) {
                                        startHolderAnimation(child, (i + 1) * 30);
                                    }
                                }
                            }
                        }
                    });
                }
            }
            int rvTop = rv.getTop();
            int btnTop = btn != null ? btn.getTop() : 0;
            int row2Top = rvTop + btnTop + btnH;
            int bottomPad = hCur - rvTop - rowH;
            if (bottomPad <= 0 || bottomPad > AndroidUtilities.dp(100)) {
                bottomPad = st.bottomPad > 0 ? st.bottomPad : AndroidUtilities.dp(66);
            }
            // cells are tall but emojis are small: pull the rows closer together
            int rowGapReduce = AndroidUtilities.dp(14);
            int targetRclH = row2Top + btnH + bottomPad - rowGapReduce;

            ViewGroup.LayoutParams rvLp = rv.getLayoutParams();
            rvLp.height = rowH;
            rv.setLayoutParams(rvLp);
            ViewGroup.LayoutParams rclLp = rcl.getLayoutParams();
            rclLp.height = targetRclH;
            rcl.setLayoutParams(rclLp);
            rcl.requestLayout();
            try {
                if (rcl.getParent() instanceof View) {
                    ((View) rcl.getParent()).requestLayout();
                }
            } catch (Throwable ignore) {
            }
            restoreRow1(rcl);
            reclipRow2(rcl, st);
            LinearLayout row2v = st.row2;
            if (row2v != null) {
                movePlusToRow2(rcl, row2v, st, cellW, btnH);
            }
            if (vr8 != null) {
                ensureX8(rcl, st, vr8, cellW, btnH);
            }
            int prevTargetH = st.targetRclHeight;
            st.targetRclHeight = targetRclH;
            st.targetRvHeight = rowH;
            st.bottomPad = bottomPad;
            st.btnHeight = btnH;
            st.cellWidth = cellW;
            st.rvTop = rvTop;
            st.pending = false;
            anyExtraRowActive = true;
            hideNativeNext(rcl);
            if (prevTargetH != targetRclH || rcl.getMeasuredHeight() != targetRclH) {
                requestElevatedReflowIfNeeded(rcl);
            }
        } catch (Throwable t) {
            log("finishExtraRow: " + t);
            synchronized (extraStates) {
                ExtraRowState st = extraStates.get(rcl);
                if (st != null) {
                    st.pending = false;
                }
            }
        }
    }

    private static void repostExtra(final ReactionsContainerLayout rcl,
                                    final ArrayList<Object> items,
                                    final Object vr8,
                                    final int tries) {
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                finishExtraRow(rcl, items, vr8, tries + 1);
            }
        }, 16);
    }

    /**
     * The holder's middle layer (pressedBackupImageView) always gets the same
     * reaction animation; natively the panel's dispatchDraw hides it, but that
     * bookkeeping only covers recycler children. For holders we create
     * ourselves it would draw a duplicated, desynced reaction underneath.
     */
    private static void hidePressedBackup(Object holder) {
        try {
            Object pressed = fHolderPressedBackup.get(holder);
            if (pressed instanceof View) {
                ((View) pressed).setVisibility(View.GONE);
            }
        } catch (Throwable ignore) {
        }
    }

    private static LinearLayout createRow2(final ReactionsContainerLayout rcl,
                                           ArrayList<Object> items,
                                           int cellW, int btnH) {
        try {
            Context ctx = rcl.getContext();
            LinearLayout row2 = new LinearLayout(ctx);
            row2.setOrientation(LinearLayout.HORIZONTAL);
            row2.setTag("crr_row2");
            row2.setPadding(AndroidUtilities.dp(8), 0, 0, 0);
            for (int i = 0; i < items.size(); i++) {
                final Object vr = items.get(i);
                View holder = (View) cHolderView.newInstance(rcl, ctx, Boolean.TRUE);
                invokeSetReaction(holder, vr, i + 8);
                hidePressedBackup(holder);
                holder.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        try {
                            Object cr = fHolderCurrentReaction.get(v);
                            if (isVr(cr)) {
                                invokeOnReactionClicked(rcl, v, cr, false);
                            }
                        } catch (Throwable ignore) {
                        }
                    }
                });
                row2.addView(holder, new LinearLayout.LayoutParams(cellW, btnH));
            }
            return row2;
        } catch (Throwable t) {
            log("createRow2: " + t);
            return null;
        }
    }

    private static void reclipRow2(ReactionsContainerLayout rcl, ExtraRowState st) {
        try {
            View row2 = st != null && st.row2 != null ? st.row2 : rcl.findViewWithTag("crr_row2");
            if (row2 == null) {
                return;
            }
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(0);
            gd.setCornerRadius(AndroidUtilities.dp(16));
            row2.setBackground(gd);
            row2.setClipToOutline(true);
        } catch (Throwable ignore) {
        }
    }

    private static void restoreRow1(ReactionsContainerLayout rcl) {
        try {
            ViewGroup rv = rcl.recyclerListView;
            if (!(rv instanceof ViewGroup)) {
                return;
            }
            ViewGroup vg = (ViewGroup) rv;
            int w = AndroidUtilities.dp(36);
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                ViewGroup.LayoutParams lp = c.getLayoutParams();
                if (lp == null) {
                    continue;
                }
                boolean changed = false;
                if (lp.width != w) {
                    lp.width = w;
                    changed = true;
                }
                if (lp instanceof FrameLayout.LayoutParams
                        && ((FrameLayout.LayoutParams) lp).leftMargin != 0) {
                    ((FrameLayout.LayoutParams) lp).leftMargin = 0;
                    changed = true;
                }
                if (changed) {
                    c.setLayoutParams(lp);
                }
            }
        } catch (Throwable ignore) {
        }
    }

    private static View plusButton(ReactionsContainerLayout rcl) {
        Object o = getField(fPlusIcon, rcl);
        return o instanceof View ? (View) o : null;
    }

    private static void movePlusToRow2(ReactionsContainerLayout rcl, LinearLayout row2, ExtraRowState st, int cellW, int btnH) {
        try {
            if (row2 == null) {
                return;
            }
            View existingPlus = st != null && st.plus2 != null ? st.plus2 : row2.findViewWithTag("crr_plus2");
            if (existingPlus != null && existingPlus.getParent() != null) {
                if (st != null) {
                    st.plus2 = existingPlus;
                }
                return;
            }
            Context ctx = rcl.getContext();
            if (cInternalImageView == null) {
                return;
            }
            ImageView plus2 = (ImageView) cInternalImageView.newInstance(rcl, ctx);
            plus2.setTag("crr_plus2");
            View orig = plusButton(rcl);
            if (orig instanceof ImageView) {
                try {
                    android.graphics.drawable.Drawable d = ((ImageView) orig).getDrawable();
                    if (d != null) {
                        plus2.setImageDrawable(d);
                    }
                    plus2.setScaleType(((ImageView) orig).getScaleType());
                    android.graphics.ColorFilter cf = ((ImageView) orig).getColorFilter();
                    if (cf != null) {
                        plus2.setColorFilter(cf);
                    }
                } catch (Throwable ignore) {
                }
            }
            try {
                GradientDrawable circle = new GradientDrawable();
                circle.setShape(GradientDrawable.OVAL);
                int c1 = Theme.getColor(Theme.key_actionBarDefaultSubmenuItemIcon);
                int c2 = Theme.getColor(Theme.key_dialogBackground);
                circle.setColor(ColorUtils.blendARGB(c1, c2, 0.7f));
                plus2.setBackground(circle);
            } catch (Throwable ignore) {
            }
            int dia = cellW - AndroidUtilities.dp(6);
            if (dia < AndroidUtilities.dp(20)) {
                dia = cellW;
            }
            FrameLayout plusCell = new FrameLayout(ctx);
            plusCell.setTag("crr_plus2_cell");
            plusCell.addView(plus2, new FrameLayout.LayoutParams(dia, dia, Gravity.CENTER));
            row2.addView(plusCell, new LinearLayout.LayoutParams(cellW, btnH));
            plus2.setVisibility(View.VISIBLE);
            if (st != null) {
                st.plus2 = plus2;
            }
            bindPlusClick(plus2, rcl);
        } catch (Throwable t) {
            log("movePlus: " + t);
        }
    }

    private static void bindPlusClick(View plus2, final ReactionsContainerLayout rcl) {
        if (plus2 == null || plus2.hasOnClickListeners()) {
            return;
        }
        plus2.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    if (mShowCustomDialog != null) {
                        mShowCustomDialog.invoke(rcl);
                    }
                } catch (Throwable ignore) {
                    // fall back to the native click behaviour
                    try {
                        rcl.performClick();
                    } catch (Throwable ignore2) {
                    }
                }
            }
        });
    }

    private static void ensureX8(final ReactionsContainerLayout rcl,
                                 final ExtraRowState st,
                                 Object vr8,
                                 int cellW, int btnH) {
        try {
            if ((st != null && st.x8 != null) || rcl.findViewWithTag("crr_x8") != null || cHolderView == null || mSetReaction == null) {
                return;
            }
            Context ctx = rcl.getContext();
            final View x8 = (View) cHolderView.newInstance(rcl, ctx, Boolean.TRUE);
            x8.setTag("crr_x8");
            invokeSetReaction(x8, vr8, -1);
            hidePressedBackup(x8);
            x8.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    try {
                        Object cr = fHolderCurrentReaction.get(x8);
                        if (isVr(cr)) {
                            invokeOnReactionClicked(rcl, v, cr, false);
                        }
                    } catch (Throwable ignore) {
                    }
                }
            });
            rcl.addView(x8, new FrameLayout.LayoutParams(cellW, btnH, Gravity.TOP | Gravity.LEFT));
            if (st != null) {
                st.x8 = x8;
            }
            startHolderAnimation(x8, 210);
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    positionX8(rcl, st);
                    startHolderAnimation(x8, 210);
                }
            });
        } catch (Throwable t) {
            log("ensureX8: " + t);
        }
    }

    private static void positionX8(ReactionsContainerLayout rcl, ExtraRowState st) {
        try {
            View x8 = st != null ? st.x8 : rcl.findViewWithTag("crr_x8");
            if (x8 == null) {
                return;
            }
            Object crc = getField(fCustomContainer, rcl);
            ViewGroup rv = rcl.recyclerListView;
            if (rv == null) {
                return;
            }
            View anchor = crc instanceof View && ((View) crc).getWidth() > 0
                    && ((View) crc).getHeight() > 0 ? (View) crc : null;
            if (anchor == null && rv.getChildCount() > 7) {
                View c8 = rv.getChildAt(7);
                if (c8 != null && c8.getWidth() > 0 && c8.getHeight() > 0) {
                    anchor = c8;
                }
            }
            if (anchor == null) {
                return;
            }
            ViewGroup.LayoutParams lpRaw = x8.getLayoutParams();
            if (!(lpRaw instanceof FrameLayout.LayoutParams)) {
                return;
            }
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) lpRaw;
            int nl = rv.getLeft() - rcl.getPaddingLeft() + anchor.getLeft();
            int nt = rv.getTop() - rcl.getPaddingTop() + anchor.getTop();
            if (lp.leftMargin != nl || lp.topMargin != nt
                    || lp.width != anchor.getWidth() || lp.height != anchor.getHeight()) {
                lp.leftMargin = nl;
                lp.topMargin = nt;
                lp.width = anchor.getWidth();
                lp.height = anchor.getHeight();
                lp.gravity = Gravity.TOP | Gravity.LEFT;
                x8.setLayoutParams(lp);
            }
            if (x8.getVisibility() != View.VISIBLE) {
                x8.setVisibility(View.VISIBLE);
            }
        } catch (Throwable ignore) {
        }
    }

    private static void hideNativeNext(ReactionsContainerLayout rcl) {
        if (rcl == null) {
            return;
        }
        try {
            View x = rcl.nextRecentReaction;
            if (x != null && x.getVisibility() != View.GONE) {
                x.setVisibility(View.GONE);
            }
            rcl.isHiddenNextReaction = true;
        } catch (Throwable ignore) {
        }
    }

    private static void syncExtraRow(ReactionsContainerLayout rcl, ExtraRowState st) {
        try {
            if (st == null || st.pending || st.keys == null || st.btnHeight <= 0) {
                return;
            }
            ViewGroup rv = rcl.recyclerListView;
            if (rv == null) {
                return;
            }
            View row2 = st.row2;
            if (row2 == null || row2.getWidth() <= 0 || row2.getHeight() <= 0) {
                return;
            }
            try {
                if (rcl.getPullingLeftProgress() > 0f) {
                    return;
                }
            } catch (Throwable ignore) {
            }
            ViewGroup.LayoutParams lp = rcl.getLayoutParams();
            if (lp != null && lp.height != st.targetRclHeight) {
                lp.height = st.targetRclHeight;
                rcl.setLayoutParams(lp);
            }
            ViewGroup.LayoutParams rvLp = rv.getLayoutParams();
            if (rvLp != null && rvLp.height != st.targetRvHeight) {
                rvLp.height = st.targetRvHeight;
                rv.setLayoutParams(rvLp);
            }
            positionX8(rcl, st);
            hideNativeNext(rcl);
        } catch (Throwable ignore) {
        }
    }

    private static void teardownExtraRow(ReactionsContainerLayout rcl, ExtraRowState st) {
        try {
            View prev2 = st.row2 != null ? st.row2 : rcl.findViewWithTag("crr_row2");
            if (prev2 != null) {
                try {
                    View x = rcl.nextRecentReaction;
                    if (x != null && x.getParent() == prev2) {
                        ((ViewGroup) prev2).removeView(x);
                        rcl.addView(x, new FrameLayout.LayoutParams(AndroidUtilities.dp(36), -1));
                    }
                } catch (Throwable ignore) {
                }
                try {
                    rcl.removeView(prev2);
                } catch (Throwable ignore) {
                }
                try {
                    ViewGroup.LayoutParams lp = rcl.getLayoutParams();
                    if (lp != null) {
                        lp.height = -2;
                        rcl.setLayoutParams(lp);
                        rcl.requestLayout();
                        requestElevatedReflowIfNeeded(rcl);
                    }
                } catch (Throwable ignore) {
                }
            }
            try {
                View x8 = st.x8 != null ? st.x8 : rcl.findViewWithTag("crr_x8");
                if (x8 != null) {
                    rcl.removeView(x8);
                }
            } catch (Throwable ignore) {
            }
            st.row2 = null;
            st.x8 = null;
            st.plus2 = null;
            // return "+" to its native container
            try {
                Object crcO = getField(fCustomContainer, rcl);
                View plus = plusButton(rcl);
                if (crcO instanceof ViewGroup && plus != null) {
                    ViewGroup crc = (ViewGroup) crcO;
                    ViewGroup parent = plus.getParent() instanceof ViewGroup
                            ? (ViewGroup) plus.getParent() : null;
                    if (parent != null && parent != crc) {
                        parent.removeView(plus);
                    }
                    if (plus.getParent() == null) {
                        crc.addView(plus, new FrameLayout.LayoutParams(
                                AndroidUtilities.dp(30), AndroidUtilities.dp(30), Gravity.CENTER));
                    }
                    crc.setVisibility(View.VISIBLE);
                }
            } catch (Throwable ignore) {
            }
            try {
                if (rcl.nextRecentReaction != null) {
                    rcl.nextRecentReaction.setVisibility(View.VISIBLE);
                    rcl.isHiddenNextReaction = false;
                }
            } catch (Throwable ignore) {
            }
            st.keys = null;
            restoreRow1(rcl);
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    restoreRow1(rcl);
                }
            }, 250);
            synchronized (extraStates) {
                extraStates.remove(rcl);
                if (extraStates.isEmpty()) {
                    anyExtraRowActive = false;
                }
            }
        } catch (Throwable t) {
            log("teardown: " + t);
        }
    }

    // ==================================================================
    // localization (ru / en, follows the app language)
    // ==================================================================

    private static boolean isRu() {
        try {
            LocaleController lc = LocaleController.getInstance();
            if (lc != null) {
                Locale l = lc.getCurrentLocale();
                if (l != null && l.getLanguage() != null && l.getLanguage().toLowerCase().startsWith("ru")) {
                    return true;
                }
                Locale sysL = lc.getSystemDefaultLocale();
                if (sysL != null && sysL.getLanguage() != null && sysL.getLanguage().toLowerCase().startsWith("ru")) {
                    return true;
                }
            }
        } catch (Throwable ignore) {
        }
        try {
            Locale l = Locale.getDefault();
            if (l != null && l.getLanguage() != null && l.getLanguage().toLowerCase().startsWith("ru")) {
                return true;
            }
        } catch (Throwable ignore) {
        }
        return false;
    }

    private static String loc(String en, String ru) {
        return isRu() ? ru : en;
    }

    // ==================================================================
    // Material Design 3 (M3 / Material You) Semantic Color Tokens
    // Supports Android 12+ Dynamic Color with tonal M3 fallback
    // ==================================================================

    public static class M3Palette {
        public final boolean dark;
        public final int surface;
        public final int surfaceContainerLow;
        public final int surfaceContainer;
        public final int surfaceContainerHigh;
        public final int surfaceContainerHighest;

        public final int primary;
        public final int onPrimary;
        public final int primaryContainer;
        public final int onPrimaryContainer;

        public final int secondaryContainer;
        public final int onSecondaryContainer;

        public final int onSurface;
        public final int onSurfaceVariant;
        public final int outline;
        public final int outlineVariant;

        private static int getSysColor(Context ctx, String name, int fallback) {
            if (ctx != null && Build.VERSION.SDK_INT >= 31) {
                try {
                    int id = ctx.getResources().getIdentifier(name, "color", "android");
                    if (id != 0) {
                        return ctx.getColor(id);
                    }
                } catch (Throwable ignored) {
                }
            }
            return fallback;
        }

        private static int blend(int color1, int color2, float ratio) {
            float inv = 1.0f - ratio;
            int r = (int) (Color.red(color1) * inv + Color.red(color2) * ratio);
            int g = (int) (Color.green(color1) * inv + Color.green(color2) * ratio);
            int b = (int) (Color.blue(color1) * inv + Color.blue(color2) * ratio);
            return Color.rgb(
                    Math.min(255, Math.max(0, r)),
                    Math.min(255, Math.max(0, g)),
                    Math.min(255, Math.max(0, b))
            );
        }

        public static M3Palette resolve(Context ctx) {
            boolean isDark = Theme.isCurrentThemeDark();
            return new M3Palette(ctx, isDark);
        }

        private M3Palette(Context ctx, boolean isDark) {
            this.dark = isDark;
            if (isDark) {
                int n900 = getSysColor(ctx, "system_neutral1_900", 0xFF191C20);
                int n800 = getSysColor(ctx, "system_neutral1_800", 0xFF2E3135);
                int n1000 = getSysColor(ctx, "system_neutral1_1000", 0xFF0C0E12);
                int n100 = getSysColor(ctx, "system_neutral1_100", 0xFFE2E2E9);
                int nv200 = getSysColor(ctx, "system_neutral2_200", 0xFFC4C6D0);
                int nv400 = getSysColor(ctx, "system_neutral2_400", 0xFF8E9099);
                int nv700 = getSysColor(ctx, "system_neutral2_700", 0xFF44474F);

                this.surface = blend(n900, n1000, 0.55f);
                this.surfaceContainerLow = blend(n900, n1000, 0.25f);
                this.surfaceContainer = n900;
                this.surfaceContainerHigh = blend(n900, n800, 0.45f);
                this.surfaceContainerHighest = blend(n900, n800, 0.85f);

                this.primary = getSysColor(ctx, "system_accent1_200", 0xFFB0C6FF);
                this.onPrimary = getSysColor(ctx, "system_accent1_800", 0xFF002D6E);
                this.primaryContainer = getSysColor(ctx, "system_accent1_700", 0xFF28437F);
                this.onPrimaryContainer = getSysColor(ctx, "system_accent1_100", 0xFFD9E2FF);

                this.secondaryContainer = getSysColor(ctx, "system_accent2_700", 0xFF3E4759);
                this.onSecondaryContainer = getSysColor(ctx, "system_accent2_100", 0xFFDAE2F9);

                this.onSurface = n100;
                this.onSurfaceVariant = nv200;
                this.outline = nv400;
                this.outlineVariant = nv700;
            } else {
                int n10 = getSysColor(ctx, "system_neutral1_10", 0xFFFBFBFF);
                int n50 = getSysColor(ctx, "system_neutral1_50", 0xFFF0F1F8);
                int n100 = getSysColor(ctx, "system_neutral1_100", 0xFFE3E5EE);
                int n900 = getSysColor(ctx, "system_neutral1_900", 0xFF1A1B20);
                int nv700 = getSysColor(ctx, "system_neutral2_700", 0xFF45464F);
                int nv500 = getSysColor(ctx, "system_neutral2_500", 0xFF757780);
                int nv200 = getSysColor(ctx, "system_neutral2_200", 0xFFC5C6D0);

                this.surface = blend(n10, n50, 0.25f);
                this.surfaceContainerLow = blend(n10, n50, 0.55f);
                this.surfaceContainer = n50;
                this.surfaceContainerHigh = blend(n50, n100, 0.50f);
                this.surfaceContainerHighest = n100;

                this.primary = getSysColor(ctx, "system_accent1_600", 0xFF3E5AA9);
                this.onPrimary = 0xFFFFFFFF;
                this.primaryContainer = getSysColor(ctx, "system_accent1_100", 0xFFD9E2FF);
                this.onPrimaryContainer = getSysColor(ctx, "system_accent1_900", 0xFF001945);

                this.secondaryContainer = getSysColor(ctx, "system_accent2_100", 0xFFDAE2F9);
                this.onSecondaryContainer = getSysColor(ctx, "system_accent2_900", 0xFF131C2B);

                this.onSurface = n900;
                this.onSurfaceVariant = nv700;
                this.outline = nv500;
                this.outlineVariant = nv200;
            }
        }
    }

    public static Drawable createM3Ripple(int bgColor, int rippleColor, float topRadiusDp, float bottomRadiusDp, int strokeColor) {
        float tR = AndroidUtilities.dp(topRadiusDp);
        float bR = AndroidUtilities.dp(bottomRadiusDp);
        float[] radii = new float[]{tR, tR, tR, tR, bR, bR, bR, bR};

        GradientDrawable content = new GradientDrawable();
        content.setColor(bgColor);
        content.setCornerRadii(radii);
        if (strokeColor != 0) {
            content.setStroke(AndroidUtilities.dp(1), strokeColor);
        }

        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadii(radii);

        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    public static GradientDrawable createM3Shape(int bgColor, float topRadiusDp, float bottomRadiusDp, int strokeColor) {
        float tR = AndroidUtilities.dp(topRadiusDp);
        float bR = AndroidUtilities.dp(bottomRadiusDp);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadii(new float[]{tR, tR, tR, tR, bR, bR, bR, bR});
        if (strokeColor != 0) {
            gd.setStroke(AndroidUtilities.dp(1), strokeColor);
        }
        return gd;
    }

    // ==================================================================
    // picker (Material Design 3 BaseFragment + CustomReactionEditText)
    // ==================================================================

    public static void pyShowPicker(Object contextObj) {
        try {
            BaseFragment target = null;
            if (contextObj instanceof BaseFragment) {
                target = (BaseFragment) contextObj;
            }
            if (target == null) {
                try {
                    target = LaunchActivity.getLastFragment();
                } catch (Throwable ignore) {
                }
            }
            if (target != null) {
                target.presentFragment(new ReactionsPickerActivity());
            } else {
                log("pyShowPicker: no active BaseFragment found");
            }
        } catch (Throwable t) {
            log("pyShowPicker: " + t);
        }
    }

    public static void pyOpenPickerFragment(Object fragmentObj) {
        pyShowPicker(fragmentObj);
    }

    public static class ReactionsPickerActivity extends BaseFragment {
        private CustomReactionEditText editText;
        private SelectAnimatedEmojiDialog emojiDialog;
        private BackSpaceButtonView backspaceView;
        private FrameLayout bottomWrap;
        private ScrollView topScroll;
        private LinearLayout topContainer;
        private TextView countBadge;
        private final ArrayList<String> selected = new ArrayList<>();
        private final ArrayList<Integer> itemCharOffsets = new ArrayList<>();
        private final HashMap<String, Object> availableByEmoji = new HashMap<>();
        private int cursorIndex = 0;
        private boolean isUpdatingText = false;
        private boolean changed = false;
        private final ArrayList<XC_MethodHook.Unhook> pickerHooks = new ArrayList<>();

        @Override
        public boolean onFragmentCreate() {
            List<String> cfg = cfgItems;
            if (cfg == null) {
                readPrefsIntoConfig();
                cfg = cfgItems;
            }
            if (cfg != null) {
                for (String s : cfg) {
                    if (s != null && !s.trim().isEmpty()) {
                        selected.add(normalizeItem(s));
                    }
                }
            }
            try {
                List<?> avail = MediaDataController.getInstance(currentAccount).getReactionsList();
                if (avail != null) {
                    for (int i = 0; i < avail.size(); i++) {
                        Object r = avail.get(i);
                        String rx = getStrFieldCompat(r, "reaction");
                        if (r != null && rx != null) {
                            availableByEmoji.put(rx.replace("\uFE0F", ""), r);
                        }
                    }
                }
            } catch (Throwable ignore) {
            }
            cursorIndex = selected.size();
            return super.onFragmentCreate();
        }

        @Override
        public boolean isSupportEdgeToEdge() {
            return true;
        }

        @Override
        public void onInsets(int left, int top, int right, int bottom) {
            if (bottomWrap != null) {
                bottomWrap.setPadding(left, 0, right, bottom);
            } else if (topContainer != null) {
                topContainer.setPadding(
                        AndroidUtilities.dp(16) + left,
                        AndroidUtilities.dp(12),
                        AndroidUtilities.dp(16) + right,
                        AndroidUtilities.dp(16) + bottom
                );
            }
        }

        private void styleActionBarM3(M3Palette pal) {
            if (actionBar == null) {
                return;
            }
            actionBar.setBackgroundColor(pal.surface);
            actionBar.setTitleColor(pal.onSurface);
            try {
                actionBar.setSubtitleColor(pal.onSurfaceVariant);
            } catch (Throwable ignore) {
            }
            actionBar.setItemsColor(pal.onSurface, false);
            actionBar.setItemsBackgroundColor(pal.surfaceContainerHigh, false);
            actionBar.setCastShadows(false);
        }

        private TextView createM3PillButton(Context context, String label, int bgColor, int fgColor, int strokeColor) {
            TextView btn = new TextView(context);
            btn.setText(label);
            btn.setAllCaps(false);
            btn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            btn.setTypeface(Typeface.DEFAULT_BOLD);
            btn.setTextColor(fgColor);
            btn.setGravity(Gravity.CENTER);
            btn.setSingleLine(true);
            btn.setEllipsize(TextUtils.TruncateAt.END);
            int rippleColor = (fgColor & 0x00FFFFFF) | 0x26000000;
            btn.setBackground(createM3Ripple(bgColor, rippleColor, 999, 999, strokeColor));
            btn.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(8),
                    AndroidUtilities.dp(14), AndroidUtilities.dp(8));
            btn.setClickable(true);
            btn.setFocusable(true);
            return btn;
        }

        @Override
        public View createView(Context context) {
            final M3Palette pal = M3Palette.resolve(context);

            actionBar.setBackButtonDrawable(new BackDrawable(false));
            actionBar.setTitle(loc("Pick reactions", "Выбор реакций"));
            styleActionBarM3(pal);
            updateSubtitle();

            ActionBarMenu menu = actionBar.createMenu();
            int doneIcon = getDrawableIdCompat(actionBar.getContext(), "ic_ab_done");
            menu.addItem(1, doneIcon);

            actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
                @Override
                public void onItemClick(int id) {
                    if (actionBar != null) {
                        actionBar.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    }
                    if (id == -1 || id == 1) {
                        saveAndExit();
                    }
                }
            });

            FrameLayout root = new FrameLayout(context);
            root.setBackgroundColor(pal.surface);

            LinearLayout content = new LinearLayout(context);
            content.setOrientation(LinearLayout.VERTICAL);
            root.addView(content, LayoutHelper.createFrame(-1, -1));

            int navBottom = 0;
            try {
                navBottom = AndroidUtilities.navigationBarHeight;
            } catch (Throwable ignore) {
            }

            // ---- Top scrollable M3 surface with tonal cards ----
            topScroll = new ScrollView(context);
            topScroll.setFillViewport(true);
            topScroll.setClipToPadding(false);
            topScroll.setVerticalScrollBarEnabled(false);
            topScroll.setBackgroundColor(pal.surface);

            topContainer = new LinearLayout(context);
            topContainer.setOrientation(LinearLayout.VERTICAL);
            topContainer.setClipToPadding(false);
            topContainer.setPadding(
                    AndroidUtilities.dp(16),
                    AndroidUtilities.dp(10),
                    AndroidUtilities.dp(16),
                    AndroidUtilities.dp(14)
            );
            topScroll.addView(topContainer, new FrameLayout.LayoutParams(-1, -2));

            // 1. Primary M3 Tonal Card (top segment: 24dp top, 6dp bottom)
            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(createM3Shape(pal.surfaceContainer, 24, 6, 0));
            card.setPadding(
                    AndroidUtilities.dp(16),
                    AndroidUtilities.dp(16),
                    AndroidUtilities.dp(16),
                    AndroidUtilities.dp(14)
            );

            LinearLayout headerRow = new LinearLayout(context);
            headerRow.setOrientation(LinearLayout.HORIZONTAL);
            headerRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView titleView = new TextView(context);
            titleView.setText(loc("Selected reactions", "Выбранные реакции"));
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            titleView.setTypeface(Typeface.DEFAULT_BOLD);
            titleView.setTextColor(pal.onSurface);

            countBadge = new TextView(context);
            countBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            countBadge.setTypeface(Typeface.DEFAULT_BOLD);
            countBadge.setGravity(Gravity.CENTER);
            countBadge.setMinWidth(AndroidUtilities.dp(32));
            countBadge.setPadding(
                    AndroidUtilities.dp(10), AndroidUtilities.dp(4),
                    AndroidUtilities.dp(10), AndroidUtilities.dp(4)
            );
            countBadge.setTextColor(pal.onPrimaryContainer);
            countBadge.setBackground(createM3Shape(pal.primaryContainer, 999, 999, 0));

            headerRow.addView(titleView, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            headerRow.addView(countBadge, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            card.addView(headerRow, LayoutHelper.createLinear(-1, -2, 0, 0, 0, 12));

            // M3 Outlined Input Field Container (12dp radius, 1dp outlineVariant)
            LinearLayout editRow = new LinearLayout(context);
            editRow.setOrientation(LinearLayout.HORIZONTAL);
            editRow.setGravity(Gravity.CENTER_VERTICAL);
            editRow.setBackground(createM3Shape(pal.surfaceContainerLow, 12, 12, pal.outlineVariant));
            editRow.setPadding(
                    AndroidUtilities.dp(12), AndroidUtilities.dp(4),
                    AndroidUtilities.dp(8), AndroidUtilities.dp(4)
            );

            editText = new CustomReactionEditText(context, getResourceProvider(), 200) {
                @Override
                public void onSelectionChanged(int selStart, int selEnd) {
                    super.onSelectionChanged(selStart, selEnd);
                    if (!isUpdatingText && selStart >= 0) {
                        updateCursorFromCharOffset(selStart);
                    }
                }
            };
            editText.setFocusable(true);
            editText.setFocusableInTouchMode(true);
            editText.setClickable(true);
            editText.setLongClickable(true);
            editText.setShowSoftInputOnFocus(false);
            editText.setCursorVisible(true);
            editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22);
            editText.setTextColor(pal.onSurface);
            editText.setHintTextColor(pal.onSurfaceVariant);
            editText.setGravity(Gravity.TOP | Gravity.LEFT);
            editText.setMinLines(1);
            editText.setBackground(null);
            editText.setIncludeFontPadding(true);
            editText.setMaxLines(20);
            editText.setPadding(AndroidUtilities.dp(2), AndroidUtilities.dp(8),
                    AndroidUtilities.dp(4), AndroidUtilities.dp(8));
            editRow.addView(editText, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            backspaceView = new BackSpaceButtonView(context, getResourceProvider());
            int bsRipple = (pal.onSurface & 0x00FFFFFF) | 0x1F000000;
            backspaceView.setBackground(createM3Ripple(pal.surfaceContainerHigh, bsRipple, 999, 999, 0));
            backspaceView.setOnBackspace(new Utilities.Callback<Boolean>() {
                @Override
                public void run(Boolean fast) {
                    if (selected.isEmpty()) {
                        return;
                    }
                    if (backspaceView != null) {
                        backspaceView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    }
                    if (cursorIndex > 0) {
                        selected.remove(cursorIndex - 1);
                        cursorIndex--;
                    } else if (!selected.isEmpty()) {
                        selected.remove(0);
                        cursorIndex = 0;
                    }
                    changed = true;
                    updateUi();
                }
            });
            LinearLayout.LayoutParams bsLp = new LinearLayout.LayoutParams(
                    AndroidUtilities.dp(38), AndroidUtilities.dp(38));
            bsLp.leftMargin = AndroidUtilities.dp(8);
            editRow.addView(backspaceView, bsLp);

            card.addView(editRow, LayoutHelper.createLinear(-1, -2, 0, 0, 0, 12));

            // M3 Capsule Pill Action Row: Reset / Clear / Save
            LinearLayout actionsRow = new LinearLayout(context);
            actionsRow.setOrientation(LinearLayout.HORIZONTAL);
            actionsRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView resetBtn = createM3PillButton(
                    context,
                    loc("Reset", "Сбросить"),
                    pal.secondaryContainer,
                    pal.onSecondaryContainer,
                    0
            );
            resetBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    selected.clear();
                    for (String e : DEFAULT_EMOJI) {
                        selected.add("e:" + e);
                    }
                    cursorIndex = selected.size();
                    changed = true;
                    updateUi();
                }
            });

            TextView clearBtn = createM3PillButton(
                    context,
                    loc("Clear", "Очистить"),
                    0,
                    pal.onSurfaceVariant,
                    pal.outlineVariant
            );
            clearBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    if (!selected.isEmpty()) {
                        selected.clear();
                        cursorIndex = 0;
                        changed = true;
                        updateUi();
                    }
                }
            });

            TextView saveBtn = createM3PillButton(
                    context,
                    loc("Done", "Готово"),
                    pal.primary,
                    pal.onPrimary,
                    0
            );
            saveBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    saveAndExit();
                }
            });

            LinearLayout.LayoutParams pillLp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            pillLp1.rightMargin = AndroidUtilities.dp(8);
            actionsRow.addView(resetBtn, pillLp1);

            LinearLayout.LayoutParams pillLp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            pillLp2.rightMargin = AndroidUtilities.dp(8);
            actionsRow.addView(clearBtn, pillLp2);

            LinearLayout.LayoutParams pillLp3 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            actionsRow.addView(saveBtn, pillLp3);

            card.addView(actionsRow, LayoutHelper.createLinear(-1, -2));

            topContainer.addView(card, LayoutHelper.createLinear(-1, -2, 0, 0, 0, 3));

            // 2. Segmented M3 Tonal Hint Card (bottom segment: 6dp top, 24dp bottom)
            LinearLayout hintCard = new LinearLayout(context);
            hintCard.setOrientation(LinearLayout.HORIZONTAL);
            hintCard.setGravity(Gravity.CENTER_VERTICAL);
            hintCard.setBackground(createM3Shape(pal.surfaceContainerLow, 6, 24, 0));
            hintCard.setPadding(
                    AndroidUtilities.dp(16), AndroidUtilities.dp(12),
                    AndroidUtilities.dp(16), AndroidUtilities.dp(12)
            );

            TextView hintView = new TextView(context);
            hintView.setText(loc(
                    "Tap a reaction above to move the cursor. Tap an emoji below to add or remove it, or use backspace to delete.",
                    "Нажмите на реакцию выше, чтобы переставить курсор. Нажмите на эмодзи внизу, чтобы добавить или убрать, или кнопку удаления."
            ));
            hintView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            hintView.setLineSpacing(AndroidUtilities.dp(2), 1.0f);
            hintView.setTextColor(pal.onSurfaceVariant);
            hintCard.addView(hintView, LayoutHelper.createLinear(-1, -2));

            topContainer.addView(hintCard, LayoutHelper.createLinear(-1, -2));

            content.addView(topScroll, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

            // ---- Bottom M3 Sheet wrapping native SelectAnimatedEmojiDialog (TYPE_CHAT_REACTIONS = 6) ----
            bottomWrap = new FrameLayout(context);
            bottomWrap.setBackground(createM3Shape(pal.surfaceContainerLow, 28, 0, 0));
            bottomWrap.setClipToOutline(true);
            bottomWrap.setClipToPadding(false);
            bottomWrap.setPadding(0, 0, 0, navBottom);

            LinearLayout sheetContent = new LinearLayout(context);
            sheetContent.setOrientation(LinearLayout.VERTICAL);
            sheetContent.setGravity(Gravity.CENTER_HORIZONTAL);

            // Subtle M3 Bottom Sheet Drag Handle Pill
            View dragHandle = new View(context);
            dragHandle.setBackground(createM3Shape(pal.outlineVariant, 999, 999, 0));
            LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(
                    AndroidUtilities.dp(36), AndroidUtilities.dp(4));
            handleLp.topMargin = AndroidUtilities.dp(10);
            handleLp.bottomMargin = AndroidUtilities.dp(4);
            sheetContent.addView(dragHandle, handleLp);

            emojiDialog = createPickerEmojiDialog(
                    this, context, getResourceProvider(), pal.primary);
            if (emojiDialog == null) {
                topContainer.setPadding(
                        AndroidUtilities.dp(16),
                        AndroidUtilities.dp(10),
                        AndroidUtilities.dp(16),
                        AndroidUtilities.dp(24) + navBottom
                );
                return fragmentView = root;
            }
            installPickerHooks();
            emojiDialog.setDrawBackground(false);
            emojiDialog.setAnimationsEnabled(false);
            emojiDialog.setClipChildren(false);
            emojiDialog.setBackgroundColor(pal.surfaceContainerLow);

            ArrayList<Object> recents = new ArrayList<>();
            LinkedHashSet<String> seenRecent = new LinkedHashSet<>();
            for (int i = 0; i < selected.size(); i++) {
                Object vr = itemToVr(selected.get(i), currentAccount);
                if (vr != null && seenRecent.add(keyOf(vr))) {
                    recents.add(vr);
                }
            }
            List<String> std = standardEmojis(currentAccount);
            for (int i = 0; i < std.size(); i++) {
                String se = std.get(i);
                if (se == null || se.isEmpty()) {
                    continue;
                }
                Object vr = vrFromEmojicon(matchEmoticon(se, currentAccount));
                if (vr != null && seenRecent.add(keyOf(vr))) {
                    recents.add(vr);
                }
            }
            try {
                Method m = mSetRecentReactions;
                if (m == null) {
                    m = SelectAnimatedEmojiDialog.class.getMethod("setRecentReactions", List.class);
                    mSetRecentReactions = m;
                }
                m.invoke(emojiDialog, recents);
            } catch (Throwable ignore) {
            }

            sheetContent.addView(emojiDialog, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            bottomWrap.addView(sheetContent, LayoutHelper.createFrame(-1, -2, Gravity.BOTTOM));

            content.addView(bottomWrap, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            updateUi();
            emojiDialog.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        emojiDialog.onShow(null);
                        if (editText != null) {
                            editText.requestFocus();
                        }
                    } catch (Throwable ignore) {
                    }
                }
            });
            return fragmentView = root;
        }

        private void toggleEmoji(String key) {
            if (key == null || key.isEmpty()) {
                return;
            }
            if (emojiDialog != null) {
                emojiDialog.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            }
            int existing = selected.indexOf(key);
            if (existing >= 0) {
                selected.remove(existing);
                if (cursorIndex > existing) {
                    cursorIndex--;
                }
            } else {
                int pos = Math.max(0, Math.min(cursorIndex, selected.size()));
                selected.add(pos, key);
                cursorIndex = pos + 1;
            }
            changed = true;
            updateUi();
        }

        private void updateCursorFromCharOffset(int charOffset) {
            if (itemCharOffsets.isEmpty()) {
                cursorIndex = 0;
                return;
            }
            int bestIdx = 0;
            int bestDist = Integer.MAX_VALUE;
            for (int i = 0; i < itemCharOffsets.size(); i++) {
                int dist = Math.abs(itemCharOffsets.get(i) - charOffset);
                if (dist < bestDist) {
                    bestDist = dist;
                    bestIdx = i;
                }
            }
            cursorIndex = bestIdx;
        }

        private void updateSubtitle() {
            if (actionBar != null) {
                actionBar.setSubtitle(selected.size() + " " + loc("reactions", "реакций"));
            }
        }

        private void updateUi() {
            updateSubtitle();
            if (countBadge != null) {
                countBadge.setText(String.valueOf(selected.size()));
            }
            if (editText != null) {
                isUpdatingText = true;
                try {
                    SpannableStringBuilder ssb = new SpannableStringBuilder();
                    itemCharOffsets.clear();
                    for (int i = 0; i < selected.size(); i++) {
                        itemCharOffsets.add(ssb.length());
                        String item = selected.get(i);
                        if (item.startsWith("doc:")) {
                            try {
                                long docId = Long.parseLong(item.substring(4).trim());
                                AnimatedEmojiSpan span = ReactionsUtils.createAnimatedEmojiSpan(
                                        null, docId, editText.getFontMetricsInt());
                                span.setAdded();
                                ssb.append(ReactionsUtils.createSpannableText(span, "b"));
                            } catch (Throwable t) {
                                ssb.append("\u2B50");
                            }
                        } else {
                            String emoji = item.startsWith("e:") ? item.substring(2) : item;
                            String norm = emoji.replace("\uFE0F", "");
                            Object avail = availableByEmoji.get(norm);
                            Object animDoc = getObjFieldCompat(avail, "activate_animation");
                            String rx = getStrFieldCompat(avail, "reaction");
                            if (avail != null && animDoc != null) {
                                AnimatedEmojiSpan span = createAnimEmojiSpanCompat(animDoc, getLongFieldCompat(animDoc, "id"), editText.getFontMetricsInt());
                                if (span != null) {
                                    span.setAdded();
                                    ssb.append(ReactionsUtils.createSpannableText(span, rx != null ? rx : emoji));
                                } else {
                                    ssb.append(emoji);
                                }
                            } else {
                                try {
                                    CharSequence cs = Emoji.replaceEmoji(
                                            emoji, editText.getFontMetricsInt(), false);
                                    ssb.append(cs);
                                } catch (Throwable t) {
                                    ssb.append(emoji);
                                }
                            }
                        }
                    }
                    itemCharOffsets.add(ssb.length());
                    editText.setHint(selected.isEmpty()
                            ? loc("Tap emoji below", "Нажмите на эмодзи внизу")
                            : null);
                    editText.setText(ssb);
                    if (cursorIndex < 0) {
                        cursorIndex = 0;
                    }
                    if (cursorIndex >= itemCharOffsets.size()) {
                        cursorIndex = itemCharOffsets.size() - 1;
                    }
                    int targetChar = itemCharOffsets.get(cursorIndex);
                    editText.setSelection(Math.min(targetChar, ssb.length()));
                } finally {
                    isUpdatingText = false;
                }
            }
            if (emojiDialog != null) {
                syncDialogSelection(emojiDialog, selected, currentAccount);
            }
        }

        private void saveAndExit() {
            if (changed) {
                saveReactionsToPrefs(selected);
                readPrefsIntoConfig();
            }
            finishFragment();
        }

        @Override
        public void onResume() {
            super.onResume();
            if (editText != null) {
                editText.setFocusable(true);
                editText.setFocusableInTouchMode(true);
                editText.requestFocus();
            }
        }

        @Override
        public void onPause() {
            super.onPause();
            if (editText != null) {
                editText.setFocusable(false);
            }
        }

        @Override
        public void onTransitionAnimationEnd(boolean isOpen, boolean backward) {
            super.onTransitionAnimationEnd(isOpen, backward);
            if (isOpen && !backward) {
                if (emojiDialog != null) {
                    try {
                        emojiDialog.onShow(null);
                    } catch (Throwable ignore) {
                    }
                }
                if (editText != null) {
                    editText.setFocusable(true);
                    editText.setFocusableInTouchMode(true);
                    editText.requestFocus();
                }
            }
        }

        private SelectAnimatedEmojiDialog createPickerEmojiDialog(
                BaseFragment fragment, Context context, Theme.ResourcesProvider rp, int accentColor) {
            String[] hosts = new String[]{
                    "com.exteragram.messenger.drawer.DrawerContainer",
                    "org.telegram.ui.ReactionsDoubleTapManageActivity",
                    "org.telegram.ui.ChannelColorActivity",
                    "org.telegram.ui.PremiumPreviewFragment"
            };
            ClassLoader cl = SelectAnimatedEmojiDialog.class.getClassLoader();
            for (int h = 0; h < hosts.length; h++) {
                for (int idx = 1; idx <= 12; idx++) {
                    try {
                        Class<?> c = Class.forName(hosts[h] + "$" + idx, false, cl);
                        if (!SelectAnimatedEmojiDialog.class.isAssignableFrom(c)
                                || Modifier.isAbstract(c.getModifiers())) {
                            continue;
                        }
                        boolean unsafeOverride = false;
                        Method[] dm = c.getDeclaredMethods();
                        for (int m = 0; m < dm.length; m++) {
                            String mn = dm[m].getName();
                            if ("onLayout".equals(mn) || "getDialogId".equals(mn)
                                    || "getScrimDrawableTranslationY".equals(mn)
                                    || "willApplyEmoji".equals(mn)) {
                                unsafeOverride = true;
                                break;
                            }
                        }
                        if (unsafeOverride) {
                            continue;
                        }
                        Constructor<?>[] ctors = c.getDeclaredConstructors();
                        for (int k = 0; k < ctors.length; k++) {
                            Constructor<?> ctor = ctors[k];
                            Class<?>[] pt = ctor.getParameterTypes();
                            if (pt.length < 7
                                    || !BaseFragment.class.isAssignableFrom(pt[1])
                                    || !Context.class.isAssignableFrom(pt[2])
                                    || pt[3] != Boolean.TYPE
                                    || pt[4] != Integer.class
                                    || pt[5] != Integer.TYPE) {
                                continue;
                            }
                            Object[] args = new Object[pt.length];
                            args[0] = null;
                            args[1] = fragment;
                            args[2] = context;
                            args[3] = Boolean.FALSE;
                            args[4] = null;
                            args[5] = Integer.valueOf(6);
                            int extraInts = 0;
                            for (int a = 6; a < pt.length; a++) {
                                Class<?> t = pt[a];
                                if (t == Boolean.TYPE) {
                                    args[a] = Boolean.FALSE;
                                } else if (Theme.ResourcesProvider.class.isAssignableFrom(t)) {
                                    args[a] = rp;
                                } else if (t == Integer.TYPE) {
                                    if (extraInts == 0) {
                                        args[a] = Integer.valueOf(16);
                                    } else {
                                        args[a] = Integer.valueOf(currentAccount);
                                    }
                                    extraInts++;
                                } else if (t == Long.TYPE) {
                                    args[a] = Long.valueOf(0L);
                                } else if (t == Float.TYPE) {
                                    args[a] = Float.valueOf(0f);
                                } else {
                                    args[a] = null;
                                }
                            }
                            ctor.setAccessible(true);
                            Object inst = ctor.newInstance(args);
                            if (inst instanceof SelectAnimatedEmojiDialog) {
                                return (SelectAnimatedEmojiDialog) inst;
                            }
                        }
                    } catch (Throwable ignore) {
                    }
                }
            }
            return null;
        }

        private void registerPickerHook(XC_MethodHook.Unhook u) {
            if (u == null) {
                return;
            }
            pickerHooks.add(u);
            synchronized (hooks) {
                hooks.add(u);
            }
        }

        private void hookPickerMethodsOn(Class<?> cls, HashSet<Method> hooked) {
            if (cls == null) {
                return;
            }
            Method[] methods = cls.getDeclaredMethods();
            for (int i = 0; i < methods.length; i++) {
                Method m = methods[i];
                if (Modifier.isAbstract(m.getModifiers()) || !hooked.add(m)) {
                    continue;
                }
                String name = m.getName();
                if ("onReactionClick".equals(name)) {
                    try {
                        m.setAccessible(true);
                        registerPickerHook(XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            public void beforeHookedMethod(MethodHookParam param) {
                                if (param.thisObject != emojiDialog) {
                                    return;
                                }
                                param.setResult(null);
                                Object reaction = param.args != null && param.args.length > 1 ? param.args[1] : null;
                                if (reaction == null || vrIsStar(reaction)) {
                                    return;
                                }
                                long docId = vrDocumentId(reaction);
                                String emojicon = vrEmojicon(reaction);
                                String key;
                                if (docId != 0) {
                                    key = "doc:" + docId;
                                } else if (emojicon != null) {
                                    key = normalizeItem("e:" + emojicon);
                                } else {
                                    return;
                                }
                                toggleEmoji(key);
                            }
                        }));
                    } catch (Throwable t) {
                        log("installPickerHooks onReactionClick: " + t);
                    }
                } else if ("onStickerClick".equals(name)) {
                    try {
                        m.setAccessible(true);
                        registerPickerHook(XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            public void beforeHookedMethod(MethodHookParam param) {
                                if (param.thisObject != emojiDialog) {
                                    return;
                                }
                                param.setResult(null);
                                Object doc = (param.args != null && param.args.length > 1
                                        && param.args[1] != null
                                        && param.args[1].getClass().getName().contains("Document"))
                                        ? param.args[1] : null;
                                long dId = getLongFieldCompat(doc, "id");
                                if (doc != null && dId != 0) {
                                    toggleEmoji("doc:" + dId);
                                }
                            }
                        }));
                    } catch (Throwable t) {
                        log("installPickerHooks onStickerClick: " + t);
                    }
                } else if ("onEmojiClick".equals(name)) {
                    try {
                        m.setAccessible(true);
                        registerPickerHook(XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            public void beforeHookedMethod(MethodHookParam param) {
                                if (param.thisObject != emojiDialog) {
                                    return;
                                }
                                param.setResult(null);
                                AnimatedEmojiSpan span = param.args != null && param.args.length > 1
                                        && param.args[1] instanceof AnimatedEmojiSpan
                                        ? (AnimatedEmojiSpan) param.args[1] : null;
                                if (span != null) {
                                    long docId = span.getDocumentId();
                                    if (docId == 0) {
                                        Object sdoc = getObjFieldCompat(span, "document");
                                        docId = getLongFieldCompat(sdoc, "id");
                                    }
                                    if (docId != 0) {
                                        toggleEmoji("doc:" + docId);
                                    }
                                }
                            }
                        }));
                    } catch (Throwable t) {
                        log("installPickerHooks onEmojiClick: " + t);
                    }
                } else if ("onEmojiSelected".equals(name)) {
                    final int argc = m.getParameterTypes().length;
                    try {
                        m.setAccessible(true);
                        registerPickerHook(XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override
                            public void beforeHookedMethod(MethodHookParam param) {
                                if (param.thisObject != emojiDialog) {
                                    return;
                                }
                                param.setResult(null);
                                Long documentId = param.args != null && param.args.length > 1 && param.args[1] instanceof Long
                                        ? (Long) param.args[1] : null;
                                Object doc = (param.args != null && param.args.length > 2
                                        && param.args[2] != null
                                        && param.args[2].getClass().getName().contains("Document"))
                                        ? param.args[2] : null;
                                String emoticon = argc >= 6 && param.args != null && param.args.length > 5 && param.args[5] instanceof String
                                        ? (String) param.args[5] : null;
                                long dId = getLongFieldCompat(doc, "id");
                                if (documentId != null && documentId != 0) {
                                    toggleEmoji("doc:" + documentId);
                                } else if (doc != null && dId != 0) {
                                    toggleEmoji("doc:" + dId);
                                } else if (emoticon != null) {
                                    toggleEmoji(normalizeItem("e:" + emoticon));
                                }
                            }
                        }));
                    } catch (Throwable t) {
                        log("installPickerHooks onEmojiSelected: " + t);
                    }
                }
            }
        }

        private void installPickerHooks() {
            try {
                HashSet<Method> hooked = new HashSet<>();
                if (emojiDialog != null && emojiDialog.getClass() != SelectAnimatedEmojiDialog.class) {
                    hookPickerMethodsOn(emojiDialog.getClass(), hooked);
                }
                hookPickerMethodsOn(SelectAnimatedEmojiDialog.class, hooked);
            } catch (Throwable t) {
                log("installPickerHooks: " + t);
            }
        }

        @Override
        public void onFragmentDestroy() {
            for (int i = 0; i < pickerHooks.size(); i++) {
                XC_MethodHook.Unhook u = pickerHooks.get(i);
                try {
                    u.unhook();
                } catch (Throwable ignore) {
                }
                synchronized (hooks) {
                    hooks.remove(u);
                }
            }
            pickerHooks.clear();
            super.onFragmentDestroy();
        }

        @Override
        public boolean onBackPressed(boolean isGesture) {
            saveAndExit();
            return false;
        }
    }

    private static void syncDialogSelection(SelectAnimatedEmojiDialog dialog,
                                            ArrayList<String> selected, int account) {
        if (dialog == null) {
            return;
        }
        HashSet<Object> set = new HashSet<>();
        for (int i = 0; i < selected.size(); i++) {
            Object vr = itemToVr(selected.get(i), account);
            if (vr != null) {
                set.add(vr);
            }
        }
        try {
            Method m = mSetSelectedReactions;
            if (m == null) {
                m = SelectAnimatedEmojiDialog.class.getMethod("setSelectedReactions", HashSet.class);
                mSetSelectedReactions = m;
            }
            m.invoke(dialog, set);
            dialog.notifyDataSetChanged();
        } catch (Throwable ignore) {
        }
    }

    private static String normalizeItem(String s) {
        s = s.trim();
        if (s.startsWith("doc:")) {
            return s;
        }
        if (s.startsWith("e:")) {
            s = s.substring(2).trim();
        }
        if (s.endsWith("\uFE0F")) {
            s = s.substring(0, s.length() - 1);
        }
        return s.isEmpty() ? s : "e:" + s;
    }

    private static Object itemToVr(String item, int account) {
        try {
            if (item.startsWith("doc:")) {
                return vrFromCustomEmoji(Long.parseLong(item.substring(4).trim()));
            }
            String emoji = item.startsWith("e:") ? item.substring(2) : item;
            emoji = emoji.replace("\uFE0F", "");
            if (emoji.isEmpty()) {
                return null;
            }
            return vrFromEmojicon(matchEmoticon(emoji, account));
        } catch (Throwable t) {
            return null;
        }
    }

    private static String keyOf(Object vr) {
        String em = vrEmojicon(vr);
        if (em != null) {
            return "e:" + em.replace("\uFE0F", "");
        }
        return "d:" + vrDocumentId(vr);
    }

    // ==================================================================

    private static Object getObjFieldCompat(Object o, String name) {
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null && c != Object.class) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static String getStrFieldCompat(Object o, String name) {
        Object v = getObjFieldCompat(o, name);
        return v instanceof String ? (String) v : null;
    }

    private static boolean getBoolFieldCompat(Object o, String name) {
        Object v = getObjFieldCompat(o, name);
        return Boolean.TRUE.equals(v);
    }

    private static long getLongFieldCompat(Object o, String name) {
        Object v = getObjFieldCompat(o, name);
        return v instanceof Number ? ((Number) v).longValue() : 0L;
    }

    private static int getDrawableIdCompat(Context ctx, String name) {
        if (ctx != null) {
            try {
                int id = ctx.getResources().getIdentifier(name, "drawable", ctx.getPackageName());
                if (id != 0) return id;
            } catch (Throwable ignored) {}
        }
        try {
            return Class.forName("org.telegram.messenger.R$drawable").getField(name).getInt(null);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static AnimatedEmojiSpan createAnimEmojiSpanCompat(Object doc, long id, android.graphics.Paint.FontMetricsInt fm) {
        try {
            for (Method m : ReactionsUtils.class.getMethods()) {
                if ("createAnimatedEmojiSpan".equals(m.getName())) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 3 && pt[0].isInstance(doc) && pt[1] == long.class) {
                        return (AnimatedEmojiSpan) m.invoke(null, doc, Long.valueOf(id), fm);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void log(String msg) {
        try {
            android.util.Log.d(TAG, msg);
        } catch (Throwable ignore) {
        }
    }
}
