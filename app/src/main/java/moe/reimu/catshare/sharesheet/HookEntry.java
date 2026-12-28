package moe.reimu.catshare.sharesheet;

import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.chooser.ChooserTarget;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed module that injects live nearby 互传联盟 devices into the Android 15/16
 * IntentResolver sharesheet. CatShare exposes discovery through a ContentProvider
 * so the hook does not need Bluetooth permissions of its own.
 */
public class HookEntry implements IXposedHookLoadPackage {
    private static final String TAG = "CatShareHook";
    private static final String EXTRA_LIVE = "moe.reimu.catshare.extra.LIVE_TARGET";
    private static final String EXTRA_NAME = "moe.reimu.catshare.extra.DEVICE_NAME";
    private static final String EXTRA_ADDRESS = "moe.reimu.catshare.extra.DEVICE_ADDRESS";
    private static final String EXTRA_BRAND = "moe.reimu.catshare.extra.DEVICE_BRAND";
    private static final String[] AUTHORITIES = {
        "moe.reimu.catshare.debug.nearby",
        "moe.reimu.catshare.nearby"
    };
    private static final int MAX_DEVICES = 4;
    private static final AtomicInteger GENERATION = new AtomicInteger();
    private static final java.util.Map<String, Icon> ICONS = new java.util.HashMap<>();

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"com.android.intentresolver".equals(lpparam.packageName)) {
            return;
        }
        XposedBridge.log(TAG + ": hooking sharesheet");
        try {
            XposedHelpers.findAndHookMethod(
                "com.android.intentresolver.ChooserActivity$$ExternalSyntheticLambda9",
                lpparam.classLoader,
                "accept",
                Object.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            onShortcutsLoaded(param.thisObject);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + ": onShortcutsLoaded failed: " + t);
                        }
                    }
                });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook failed: " + t);
        }
    }

    private void onShortcutsLoaded(Object lambda) throws Throwable {
        Object chooser = XposedHelpers.getObjectField(lambda, "f$0");
        Object userHandle = XposedHelpers.getObjectField(lambda, "f$1");
        if (!(chooser instanceof Context)) {
            return;
        }
        Context context = (Context) chooser;
        Object pager = XposedHelpers.getObjectField(chooser, "mChooserMultiProfilePagerAdapter");
        if (pager == null) {
            return;
        }
        Object adapter;
        try {
            Object page = XposedHelpers.callMethod(pager, "getPageNumberForUserHandle", userHandle);
            adapter = XposedHelpers.callMethod(pager, "getListAdapterForPageNumber", page);
        } catch (Throwable t) {
            adapter = XposedHelpers.callMethod(pager, "getActiveListAdapter");
        }
        if (adapter == null) {
            return;
        }

        final int gen = GENERATION.incrementAndGet();
        final Object listAdapter = adapter;

        ProviderInfo provider = null;
        for (String auth : AUTHORITIES) {
            try {
                ProviderInfo p = context.getPackageManager().resolveContentProvider(auth, 0);
                if (p != null) {
                    provider = p;
                    break;
                }
            } catch (Throwable ignored) {
            }
        }
        if (provider == null) {
            XposedBridge.log(TAG + ": no CatShare nearby provider found");
            return;
        }
        final String authority = provider.authority;
        final ComponentName catShare = new ComponentName(
            provider.packageName, "moe.reimu.catshare.ShareActivity");
        try {
            context.getPackageManager().getActivityInfo(catShare, 0);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": CatShare ShareActivity missing in " + provider.packageName);
            return;
        }

        new Thread(() -> {
            try {
                ContentResolver cr = context.getContentResolver();
                cr.call(Uri.parse("content://" + authority), "scan", null, null);
                String pendingSig = null;
                String injectedSig = null;
                long pendingSince = 0L;
                for (int i = 0; i < 32 && GENERATION.get() == gen; i++) {
                    Thread.sleep(250);
                    Bundle out = cr.call(Uri.parse("content://" + authority), "devices", null, null);
                    String json = out == null ? null : out.getString("json");
                    if (json == null || json.equals("[]")) {
                        continue;
                    }
                    JSONArray arr = new JSONArray(json);
                    if (arr.length() == 0) {
                        continue;
                    }
                    List<ChooserTarget> targets = buildTargets(arr, catShare);
                    if (targets.isEmpty()) {
                        continue;
                    }
                    String sig = signature(arr);
                    if (sig.equals(injectedSig)) {
                        continue;
                    }
                    long now = System.currentTimeMillis();
                    if (!sig.equals(pendingSig)) {
                        pendingSig = sig;
                        pendingSince = now;
                        continue;
                    }
                    // Wait for the discovered set to settle so the row does not flicker
                    // while devices are still being reported one by one.
                    if (now - pendingSince < 500L) {
                        continue;
                    }
                    injectedSig = sig;
                    pendingSig = null;
                    new Handler(Looper.getMainLooper()).post(() -> {
                        if (GENERATION.get() == gen) {
                            inject(listAdapter, targets);
                        }
                    });
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": discovery failed: " + t);
            }
        }, "catshare-discovery").start();
    }

    private static String signature(JSONArray arr) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            sb.append(o.optString("name", "")).append('|')
              .append(o.optString("address", "")).append(';');
        }
        return sb.toString();
    }

    private List<ChooserTarget> buildTargets(JSONArray arr, ComponentName component) {
        List<ChooserTarget> out = new ArrayList<>();
        for (int i = 0; i < arr.length() && out.size() < MAX_DEVICES; i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String name = o.optString("name", "");
            if (name.isEmpty()) {
                continue;
            }
            Bundle extras = new Bundle();
            extras.putBoolean(EXTRA_LIVE, true);
            extras.putString(EXTRA_NAME, name);
            String address = o.optString("address", "");
            if (!address.isEmpty()) {
                extras.putString(EXTRA_ADDRESS, address);
            }
            if (!o.isNull("brand")) {
                String brand = o.optString("brand", "");
                if (!brand.isEmpty()) {
                    extras.putString(EXTRA_BRAND, brand);
                }
            }
            float score = 0.90f - out.size() * 0.01f;
            String brand = o.isNull("brand") ? null : o.optString("brand", null);
            out.add(new ChooserTarget(name, getIcon(brand), score, component, extras));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private void inject(Object adapter, List<ChooserTarget> targets) {
        try {
            List<Object> serviceTargets =
                (List<Object>) XposedHelpers.getObjectField(adapter, "mServiceTargets");
            if (serviceTargets == null) {
                return;
            }
            List<Object> toRemove = new ArrayList<>();
            for (Object item : serviceTargets) {
                if (item == null) {
                    continue;
                }
                try {
                    Object extras = XposedHelpers.getObjectField(item, "mChooserTargetIntentExtras");
                    if (extras instanceof Bundle && ((Bundle) extras).getBoolean(EXTRA_LIVE, false)) {
                        toRemove.add(item);
                    }
                } catch (Throwable ignored) {
                }
            }
            serviceTargets.removeAll(toRemove);

            ClassLoader cl = adapter.getClass().getClassLoader();
            Class<?> displayResolveInfo = Class.forName(
                "com.android.intentresolver.chooser.DisplayResolveInfo", false, cl);
            Method add = adapter.getClass().getMethod(
                "addServiceResults",
                displayResolveInfo, List.class, int.class, Map.class, Map.class);
            add.invoke(adapter, null, targets, 0, Collections.emptyMap(), Collections.emptyMap());
            XposedHelpers.callMethod(adapter, "notifyDataSetChanged");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": inject failed: " + t);
        }
    }

    private static synchronized Icon getIcon(String brand) {
        String key = brand == null ? "" : brand.trim().toLowerCase();
        Icon cached = ICONS.get(key);
        if (cached != null) {
            return cached;
        }
        int size = 96;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        String wordmark = null;
        int bg = Color.parseColor("#3D5AFE");
        int fg = Color.WHITE;
        switch (key) {
            case "oppo": wordmark = "oppo"; bg = 0xFF1D8F4E; break;
            case "realme": wordmark = "realme"; bg = 0xFFFFC915; fg = 0xFF111111; break;
            case "vivo": wordmark = "vivo"; bg = 0xFF415FFF; break;
            case "xiaomi": wordmark = "mi"; bg = 0xFFFF6900; break;
            case "oneplus": wordmark = "1+"; bg = 0xFFEB0028; break;
            case "meizu": wordmark = "MEIZU"; bg = 0xFF0091FF; break;
            case "samsung": wordmark = "SAMSUNG"; bg = 0xFF1428A0; break;
            case "lenovo": wordmark = "Lenovo"; bg = 0xFFE2231A; break;
            default: break;
        }
        p.setColor(bg);
        c.drawCircle(size / 2f, size / 2f, size / 2f - 2, p);
        if (wordmark != null) {
            p.setColor(fg);
            p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            p.setTextAlign(Paint.Align.CENTER);
            int len = wordmark.length();
            float scale = len <= 2 ? 0.42f : len <= 4 ? 0.30f : len <= 6 ? 0.235f : 0.19f;
            p.setTextSize(size * scale);
            float baseline = size / 2f - (p.descent() + p.ascent()) / 2f;
            c.drawText(wordmark, size / 2f, baseline, p);
        } else {
            // Generic receiver badge: screen + base.
            p.setColor(Color.WHITE);
            c.drawRoundRect(new RectF(22, 24, 74, 60), 6, 6, p);
            p.setColor(bg);
            c.drawRoundRect(new RectF(28, 30, 68, 54), 3, 3, p);
            p.setColor(Color.WHITE);
            c.drawRoundRect(new RectF(16, 64, 80, 72), 3, 3, p);
        }
        Icon icon = Icon.createWithBitmap(bmp);
        ICONS.put(key, icon);
        return icon;
    }
}
