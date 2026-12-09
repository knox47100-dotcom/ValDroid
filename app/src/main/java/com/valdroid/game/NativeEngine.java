package com.valdroid.game;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.app.ActivityManager;
import android.os.Debug;
import android.os.StatFs;
import android.content.res.AssetManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Native engine (experimental): runs the game on Unity's own ARM64 Android player instead of the Linux
 * player under box64, with the game's C# on ValDroid's ARM64 Mono through il2mono. Only present when
 * the APK was built with the ":unity" module (tools/unity-native/prepare_unity_module.sh).
 *
 * Preparing an instance builds nothing big: the player's data (globalgamemanagers, levels, assets) goes
 * into one stored zip the player mounts in place of its APK; asset bundles, saves and the game's
 * managed assemblies are read straight from the instance. Research and plan:
 * docs/research/unity-native-integration-plan.md.
 */
public final class NativeEngine {
    private static final String TAG = "ValDroid/NativeEngine";
    private static final String ACTIVITY = "com.valdroid.nativeunity.NativeUnityActivity";
    private static final String EXTRA_DATA_ARCHIVE = "valdroid.dataArchive";
    private static final String EXTRA_ENV = "valdroid.env";
    private static final String EXTRA_OVERLAY = "valdroid.overlay";
    /** The instance being played (its controls layout and settings), read by NativeGameOverlay. */
    public static final String EXTRA_INSTANCE = "valdroid.instance";
    /** Display mode (refresh rate) the frame-rate mode picked, 0 = leave the panel alone; for NativeGameOverlay. */
    public static final String EXTRA_DISPLAY_MODE = "valdroid.displayMode";
    private static final String EXTRA_BACKGROUND_TEXT = "valdroid.backgroundText";

    /** Player files packaged in the APK; they win over the game's copies of the same names. */
    private static final String PLAYER_ASSETS = "bin/Data";
    /** Android builds of engine/package assemblies that replace the game's Linux copies. */
    private static final String MANAGED_OVERRIDES_ASSETS = "valdroid_native/Managed";

    /** Unity BuildTarget: the Android player only loads serialized files tagged as Android. */
    private static final int TARGET_ANDROID = 13;
    private static final int TARGET_LINUX64 = 24;

    private NativeEngine() {}

    /** Whether this APK carries the native player module. */
    public static boolean isAvailable() {
        try {
            Class.forName(ACTIVITY);
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    /** Prepares the instance (only what changed) and returns the intent that starts the player. */
    public static Intent prepare(Context context, GameInstance instance) throws IOException {
        return prepare(context, instance, null);
    }

    /**
     * The game's Steam achievements and stats on this phone, kept by the libsteam_api stub
     * (VALDROID_STEAM_STATS) and sent to the account by SteamStatsSync.
     */
    public static File steamStatsFile(GameInstance instance) {
        return new File(new File(instance.getGamePath(), "native_engine"), "steam_stats.txt");
    }

    /** Where the crossplay sign-in leaves the Steam ticket for the game (read once, then deleted). */
    public static File steamTicketFile(GameInstance instance) {
        return new File(new File(instance.getGamePath(), "native_engine"), "steam_ticket.bin");
    }

    /**
     * As above; {@code steam} is the launch's Steam sign-in (null = offline as always). With a ticket
     * (crossplay) the game's Steam stub answers with the real SteamID, name and session ticket, and
     * Valheim logs in to PlayFab at start (ShouldTryAutoLogin). Without one a ticket left from an
     * earlier launch is removed.
     */
    public static Intent prepare(Context context, GameInstance instance, com.valdroid.SteamTicketLogin.Result steam)
            throws IOException {
        File gameDir = new File(instance.getGamePath());
        File dataDir = new File(gameDir, instance.getDataDirectoryName());
        if (!new File(dataDir, "globalgamemanagers").isFile())
            throw new IOException("game data not found in " + dataDir);
        logPreparationResources(context, gameDir);
        File workDir = new File(gameDir, "native_engine");
        if (!workDir.isDirectory() && !workDir.mkdirs()) throw new IOException("cannot create " + workDir);

        long apkStamp = apkStamp(context);
        long stageStarted = android.os.SystemClock.elapsedRealtime();
        com.valdroid.LauncherLog.line("native preparation: extracting managed overrides");
        File overrides;
        try {
            overrides = extractManagedOverrides(context, apkStamp);
            logPreparationStage("managed overrides", stageStarted, overrides);
        } catch (IOException e) {
            logPreparationStageFailure("managed overrides", stageStarted, e);
            throw e;
        }

        stageStarted = android.os.SystemClock.elapsedRealtime();
        com.valdroid.LauncherLog.line("native preparation: building Unity data archive");
        File archive;
        try {
            archive = buildDataArchive(context, dataDir, workDir, apkStamp);
            logPreparationStage("Unity data archive", stageStarted, archive);
        } catch (IOException e) {
            logPreparationStageFailure("Unity data archive", stageStarted, e);
            throw e;
        }

        stageStarted = android.os.SystemClock.elapsedRealtime();
        com.valdroid.LauncherLog.line("native preparation: preparing Mono configuration");
        File etc;
        try {
            etc = prepareMonoConfig(dataDir, workDir);
            logPreparationStage("Mono configuration", stageStarted, etc);
        } catch (IOException e) {
            logPreparationStageFailure("Mono configuration", stageStarted, e);
            throw e;
        }

        List<String> env = new ArrayList<>();
        env.add("VALDROID_IL2MONO_MANAGED=" + overrides.getAbsolutePath() + ":" + new File(dataDir, "Managed").getAbsolutePath());
        env.add("VALDROID_IL2MONO_ETC=" + etc.getAbsolutePath());
        env.add("VALDROID_IL2MONO_CWD=" + gameDir.getAbsolutePath()); // steam_appid.txt lives here
        env.add("VALDROID_IL2MONO_STREAMING_ASSETS=" + new File(dataDir, "StreamingAssets").getAbsolutePath());
        env.add("VALDROID_IL2MONO_PERSISTENT_DATA=" + instance.getUserDataDir().getAbsolutePath());

        addMods(context, instance, gameDir, dataDir, env);
        env.add("VALDROID_STEAM_STATS=" + steamStatsFile(instance).getAbsolutePath());
        boolean crossplay = steam != null && steam.ticketFile != null;
        if (crossplay) {
            env.add("VALDROID_STEAM_TICKET=" + steam.ticketFile.getAbsolutePath());
            env.add("VALDROID_STEAM_ID=" + Long.toUnsignedString(steam.steamId));
            if (steam.persona != null && !steam.persona.isEmpty()) env.add("VALDROID_STEAM_PERSONA=" + steam.persona);
        } else {
            steamTicketFile(instance).delete();
        }
        applyGameSettings(context, instance, gameDir);
        ValheimPrefsSync.setNativeInt(context, "ShouldTryAutoLogin", crossplay ? 1 : 0);
        int displayMode = graphicsSettings(context, instance.settings(), env);
        addUserEnvironment(context, instance.settings(), env);
        com.valdroid.LauncherLog.line("native engine environment: " + launchSummary(env));
        VideoPatch.restore(gameDir);   // clips an earlier test build made unreadable

        Intent intent = new Intent();
        intent.setClassName(context.getPackageName(), ACTIVITY);
        intent.putExtra(EXTRA_DATA_ARCHIVE, archive.getAbsolutePath());
        intent.putExtra(EXTRA_ENV, env.toArray(new String[0]));
        intent.putExtra(EXTRA_OVERLAY, com.valdroid.NativeGameOverlay.class.getName());
        intent.putExtra(EXTRA_INSTANCE, instance.getName());
        intent.putExtra(EXTRA_DISPLAY_MODE, displayMode);
        // "Keep running in the background" (a hosted world): the player goes on off screen, with this
        // notification meanwhile (NativeUnityActivity, BackgroundRunService).
        // A 3-4 GB phone cannot afford to keep the full Unity world awake off-screen.
        // On low-memory devices, always let Unity pause normally instead of starting the
        // foreground service and holding a wake lock in the same memory-constrained process.
        if (!isLowMemoryDevice(context) && instance.settings().isKeepRunningInBackground())
            intent.putExtra(EXTRA_BACKGROUND_TEXT, context.getString(com.valdroid.R.string.keep_running_notice));
        // Unity's own command line (the player reads the "unity" extra): ours (below), then the instance's
        // environment field for tests, VALDROID_UNITY_ARGS=-force-gfx-direct,-other (commas for spaces).
        StringBuilder unityArgs = new StringBuilder();
        String secondary = null, userArgs = null;
        for (String e : env) {
            if (e.startsWith(NO_SECONDARY + "=")) secondary = e.substring(NO_SECONDARY.length() + 1);
            if (e.startsWith("VALDROID_UNITY_ARGS=")) userArgs = e.substring("VALDROID_UNITY_ARGS=".length());
        }
        if ("1".equals(secondary)) unityArgs.append("-vulkan-disable-secondary-commandbuffers");
        if (userArgs != null && !userArgs.isEmpty())
            unityArgs.append(unityArgs.length() > 0 ? " " : "").append(userArgs.replace(',', ' '));
        if (unityArgs.length() > 0) intent.putExtra("unity", unityArgs.toString());
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }

    /**
     * Mods: the Mods screen's master switch, as in the box64 launch on native Mono (GameLauncher): the
     * bundled BepInEx is refreshed in the instance and il2mono starts its preloader (bepinex.c). The
     * DOORSTOP_* variables stand in for what Doorstop would derive from the game's executable, so
     * BepInEx finds the same game root, BepInEx folder and Managed folder as in the box64 launch.
     */
    private static void addMods(Context context, GameInstance instance, File gameDir, File dataDir, List<String> env) {
        if (!instance.settings().isModSupport()) return;
        try {
            com.valdroid.ModManager.ensureBepInEx(context, gameDir);
        } catch (IOException e) {
            Log.e(TAG, "Mods: could not set up BepInEx, starting without mods", e);
            com.valdroid.LauncherLog.line("Mods: BepInEx setup FAILED, starting without mods: " + e);
            return;
        }
        String dataName = dataDir.getName();
        String stem = dataName.endsWith("_Data") ? dataName.substring(0, dataName.length() - 5) : dataName;
        env.add("VALDROID_BEPINEX_PRELOADER=" + com.valdroid.ModManager.preloader(gameDir).getAbsolutePath());
        env.add("DOORSTOP_PROCESS_PATH=" + new File(gameDir, stem + ".x86_64").getAbsolutePath());
        env.add("DOORSTOP_MANAGED_FOLDER_DIR=" + new File(dataDir, "Managed").getAbsolutePath());
        Log.i(TAG, "Mods: BepInEx " + com.valdroid.ModManager.BEPINEX_VERSION + ", "
                + com.valdroid.ModManager.countEnabled(gameDir) + " mod(s) enabled");
    }

    /**
     * The game's own settings, as before a box64 launch: a graphics profile pressed in the launcher is
     * written into the Linux prefs (once, see GameLauncher), then whatever is newer there reaches the
     * native player's prefs.
     */
    private static void applyGameSettings(Context context, GameInstance instance, File gameDir) {
        com.valdroid.InstanceSettings is = instance.settings();
        try {
            // Valheim's normal settings are too memory-hungry for devices with <=4 GB physical RAM.
            // Apply the game's Minimal profile even to an existing instance whose prefs already
            // contain GraphicsQualityMode (the ordinary first-launch detection would otherwise
            // preserve its PC-oriented settings forever).
            if (isLowMemoryDevice(context)) {
                com.valdroid.ValheimInstanceSetup.applyGraphicsPreset(
                        gameDir, com.valdroid.InstanceSettings.GFX_MINIMAL);
                is.setGraphicsPending(com.valdroid.InstanceSettings.GFX_KEEP);
                is.setGraphicsMinimal(true);
                com.valdroid.LauncherLog.line("low-memory safety profile: Valheim Minimal graphics forced (physical RAM <= 4 GB)");
            } else {
                int pending = is.getGraphicsPending();
                if (pending != com.valdroid.InstanceSettings.GFX_KEEP) {
                    com.valdroid.ValheimInstanceSetup.applyGraphicsPreset(gameDir, pending);
                    is.setGraphicsPending(com.valdroid.InstanceSettings.GFX_KEEP);
                    if (pending == com.valdroid.InstanceSettings.GFX_MINIMAL) is.setGraphicsMinimal(true);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "graphics preset failed", t);
        }
        ValheimPrefsSync.toNative(context, gameDir);
    }

    /**
     * The launcher's graphics settings for the player, as environment for il2mono and the bridge:
     * reduced textures (always on for Valheim, as in the box64 launch: every texture drops its top mip
     * level), the render resolution preset (the fixed 720p mode becomes 720 lines filling the screen:
     * the player has no black margins) and the frame-rate cap, with "off" capping at the screen's top
     * rate. Returns the display mode the frame-rate mode wants, 0 = none.
     */
    /** True for phones whose physical RAM leaves too little headroom for Valheim's Unity player. */
    /** The POCO-class tier: devices marketed as 3 GB often report slightly below/above that. */
    private static boolean isUltraLiteDevice(Context context) {
        try {
            ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
            if (manager != null) {
                manager.getMemoryInfo(memory);
                return memory.totalMem > 0 && memory.totalMem <= 3584L * 1024L * 1024L;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Ultra Lite RAM detection failed; retaining standard low-memory profile", e);
        }
        return false;
    }

    private static boolean isLowMemoryDevice(Context context) {
        try {
            ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
            if (manager != null) {
                manager.getMemoryInfo(memory);
                return memory.totalMem > 0 && memory.totalMem <= 4L * 1024L * 1024L * 1024L;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "physical RAM detection failed; using saved graphics profile", e);
        }
        return false;
    }

    private static int graphicsSettings(Context context, com.valdroid.InstanceSettings is, List<String> env) {
        boolean lowMemoryDevice = isLowMemoryDevice(context);
        boolean ultraLite = isUltraLiteDevice(context);
        if (ultraLite) {
            // Drop five top mip levels before scene loading, trading substantial texture detail for minimum residency on this RAM tier.
            // Bridge reapplies this after quality-level changes and on OS memory-pressure callbacks.
            env.add("VALDROID_ULTRA_LITE=1");
            env.add("VALDROID_TEXTURE_MIPMAP_LIMIT=5");
            env.add("VALDROID_LOW_GPU=1");
        } else if (is.isGraphicsMinimal() || lowMemoryDevice) {
            env.add("VALDROID_TEXTURE_MIPMAP_LIMIT=2");
            env.add("VALDROID_LOW_GPU=1");
        } else if (is.getTexTier() != com.valdroid.InstanceSettings.TEX_NONE) {
            env.add("VALDROID_TEXTURE_MIPMAP_LIMIT=1");
        }
        // Mali: the game's cinematics are off (bridge NoCinematics.cs; VALDROID_SKIP_VIDEO=0 in the user's
        // environment turns them back on). Starting the intro lost the GPU on a Mali-G615 and froze the
        // picture; weaker Mali decoders refuse the clip anyway.
        if (com.valdroid.GpuInfo.isMali()) env.add("VALDROID_SKIP_VIDEO=1");
        // The landscape the overlay locks the activity to, for the bridge to lock the player to as well.
        if (is.isReverseLandscape()) env.add("VALDROID_REVERSE_LANDSCAPE=1");
        if (is.getHudScale() > 100) env.add("VALDROID_HUD_SCALE=" + is.getHudScale());
        // Unity without secondary command buffers. On a Mali-G615 Arm's driver loses the device on them
        // (the main menu, or the world right after: VK_ERROR_DEVICE_LOST, the picture frozen); with the
        // flag it ran the native engine at 50+ fps against 20-30 on the mix (POCO X6 Pro, 2026-10-07).
        // The G57, G720 and G925 run without it, and on the G720 it cost about 10 fps of 120
        // (2026-10-08), so Auto turns it on for the G615 only; another GPU with the same fault has the
        // setting. The player's Vulkan compatibility setting (Auto / On / Off) decides, and
        // VALDROID_NO_SECONDARY_CMDBUFFERS=0/1 in the environment field overrides that (added later).
        int vkCompat = is.getVulkanCompat();
        boolean noSecondary = vkCompat == com.valdroid.InstanceSettings.VK_COMPAT_ON
                || (vkCompat == com.valdroid.InstanceSettings.VK_COMPAT_AUTO && needsVulkanCompat());
        if (noSecondary) env.add(NO_SECONDARY + "=1");
        Log.i(TAG, "vulkan compatibility " + vkCompat + " -> no secondary command buffers: " + noSecondary);

        android.hardware.display.DisplayManager dm =
                (android.hardware.display.DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        android.view.Display display = dm != null ? dm.getDisplay(android.view.Display.DEFAULT_DISPLAY) : null;
        if (display != null) {
            android.view.Display.Mode mode = display.getMode();
            int sLong = Math.max(mode.getPhysicalWidth(), mode.getPhysicalHeight());
            int sShort = Math.min(mode.getPhysicalWidth(), mode.getPhysicalHeight());
            int w, h;
            if (is.getFixedResMode() != com.valdroid.InstanceSettings.FIXED_NONE) {
                h = Math.min(720, sShort);
                w = Math.round((float) sLong * h / sShort);
            } else {
                float scale = is.getEffectiveRenderScale(sLong, sShort);
                w = Math.round(sLong * scale);
                h = Math.round(sShort * scale);
            }
            // Apply the low-memory cap after either resolution path; the previous placement
            // let a saved fixed-resolution mode bypass the 50% render-target limit.
            if (ultraLite) {
                w = Math.max(320, Math.round(w * 0.40f));
                h = Math.max(240, Math.round(h * 0.40f));
            } else if (lowMemoryDevice) {
                w = Math.max(320, Math.round(w * 0.50f));
                h = Math.max(240, Math.round(h * 0.50f));
            }
            env.add("VALDROID_SCREEN_WIDTH=" + w);
            env.add("VALDROID_SCREEN_HEIGHT=" + h);
            Log.i(TAG, "render resolution " + w + "x" + h + " on " + sLong + "x" + sShort);
        }

        com.valdroid.FpsPlanner.Plan fp = com.valdroid.FpsPlanner.plan(display, is.getFpsMode());
        int cap = fp.fps > 0 ? fp.fps : com.valdroid.FpsPlanner.maxHz(display);
        // A 30 FPS ceiling avoids the extra CPU/GPU and swapchain pressure of chasing 60/90 Hz.
        if (lowMemoryDevice) cap = cap > 0 ? Math.min(cap, 30) : 30;
        if (cap > 0) env.add("VALDROID_FPS_CAP=" + cap);
        Log.i(TAG, "fps mode " + is.getFpsMode() + " -> cap " + cap + " @ " + fp.refreshHz + " Hz"
                + (fp.modeId != 0 ? " (display mode " + fp.modeId + ")" : ""));
        return fp.modeId;
    }

    /**
     * The instance's own environment variables (card Advanced), as in the box64 launch: applied after
     * everything above, so a tester can override a setting (VALDROID_SCREEN_WIDTH=0 keeps the screen's
     * own resolution, for one) without a new build.
     */
    private static void addUserEnvironment(Context context, com.valdroid.InstanceSettings is, List<String> env) {
        String raw = is.getEnvVars();
        if (raw == null || raw.trim().isEmpty()) return;
        for (String token : raw.trim().split("\\s+")) {
            int eq = token.indexOf('=');
            if (eq <= 0) continue;
            if (token.startsWith(VULKAN_DRIVER + "="))
                token = VULKAN_DRIVER + "=" + vulkanDriverPath(context, token.substring(eq + 1));
            env.add(token);
        }
    }

    private static final String VULKAN_DRIVER = "VALDROID_VULKAN_DRIVER";
    private static final String NO_SECONDARY = "VALDROID_NO_SECONDARY_CMDBUFFERS";

    /** Vulkan compatibility's Auto: the GPUs known to need it, the Mali-G615 (see graphicsSettings). */
    public static boolean needsVulkanCompat() {
        String renderer = com.valdroid.GpuInfo.query().renderer;
        return renderer != null && renderer.contains("G615");
    }


    /**
     * VALDROID_VULKAN_DRIVER (a test switch: the engine on another Vulkan driver, vkshim/driver.c) takes
     * "custom" for the driver imported in the settings (an AdrenoTools zip or a .so), a bare name for one
     * of the bundled drivers (the Turnip builds unpacked with the other libraries, or one shipped among
     * the app's own native libraries, such as a test build's libpanvk.so), or an absolute path.
     */
    private static String vulkanDriverPath(Context context, String value) {
        if (value.startsWith("/")) return value;
        if (value.equals("custom")) return com.valdroid.CustomDriverInstaller.driverFile().getAbsolutePath();
        File bundled = new File(com.valdroid.AppStorage.requireSingleton().getHomePath(),
                com.valdroid.C.deps.LIBS_ANDROID_ARM64 + "/" + value);
        File own = new File(context.getApplicationInfo().nativeLibraryDir, value);
        return (!bundled.isFile() && own.isFile() ? own : bundled).getAbsolutePath();
    }

    /** The launch settings worth seeing in a report: everything but il2mono's paths. */
    private static String launchSummary(List<String> env) {
        StringBuilder sb = new StringBuilder();
        for (String e : env) {
            if (e.startsWith("VALDROID_IL2MONO_") || e.startsWith("DOORSTOP_")) continue;
            // The player's SteamID and name stay out of the log (it goes into bug reports).
            if (e.startsWith("VALDROID_STEAM_") && !e.startsWith("VALDROID_STEAM_TICKET=")) continue;
            if (sb.length() > 0) sb.append(' ');
            if (e.startsWith("VALDROID_STEAM_TICKET=")) {
                sb.append("crossplay=on");
                continue;
            }
            sb.append(e.startsWith("VALDROID_BEPINEX_PRELOADER=") ? "mods=on" : e);
        }
        return sb.length() > 0 ? sb.toString() : "(defaults)";
    }

    private static void logPreparationStage(String name, long started, File output) {
        long elapsed = android.os.SystemClock.elapsedRealtime() - started;
        String message = "native preparation completed " + name + " in " + elapsed
                + "ms, outputBytes=" + (output != null && output.isFile() ? output.length() : -1);
        Log.i(TAG, message);
        com.valdroid.LauncherLog.line(message);
    }

    private static void logPreparationStageFailure(String name, long started, IOException error) {
        long elapsed = android.os.SystemClock.elapsedRealtime() - started;
        String message = "native preparation FAILED at " + name + " after " + elapsed + "ms: " + error;
        Log.e(TAG, message, error);
        com.valdroid.LauncherLog.line(message);
    }

    /**
     * Capture the resource baseline before archive extraction and Mono preparation. These values help
     * distinguish preparation-time pressure from a later Unity/GPU failure on low-memory devices.
     */
    private static void logPreparationResources(Context context, File gameDir) {
        try {
            ActivityManager manager =
                    (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
            if (manager != null) manager.getMemoryInfo(memory);
            StatFs storage = new StatFs(gameDir.getAbsolutePath());
            long pssBytes = Debug.getPss() * 1024L;
            String report = "native preparation resources: totalRAM="
                    + (memory.totalMem / (1024 * 1024)) + "MB, availableRAM="
                    + (memory.availMem / (1024 * 1024)) + "MB, lowMemory=" + memory.lowMemory
                    + ", launcherPSS=" + (pssBytes / (1024 * 1024)) + "MB, freeGameStorage="
                    + (storage.getAvailableBytes() / (1024 * 1024)) + "MB";
            Log.i(TAG, report);
            com.valdroid.LauncherLog.line(report);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not collect native preparation resource baseline", e);
            com.valdroid.LauncherLog.line("native preparation resource baseline unavailable: " + e);
        }
    }

    private static long apkStamp(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.lastUpdateTime;
        } catch (Exception e) {
            return 0;
        }
    }

    // ---- managed overrides: copied out of the APK once per install ---------------------------

    private static File extractManagedOverrides(Context context, long apkStamp) throws IOException {
        File dir = new File(context.getFilesDir(), "native_engine/Managed");
        File stamp = new File(dir, ".stamp");
        if (dir.isDirectory() && readStamp(stamp) == apkStamp && apkStamp != 0) return dir;

        AssetManager assets = context.getAssets();
        String[] names = assets.list(MANAGED_OVERRIDES_ASSETS);
        if (names == null || names.length == 0)
            throw new IOException("no managed overrides in the APK; existing overrides were left untouched");

        // Stage the complete new set beside the live directory. A failed extraction must never erase
        // the last working Mono assemblies (important when an APK update is interrupted or incomplete).
        File parent = dir.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs()))
            throw new IOException("cannot create managed override parent directory");
        File staging = new File(parent, "Managed.tmp");
        File backup = new File(parent, "Managed.bak");
        if (!dir.exists() && backup.isDirectory()) {
            File backupStamp = new File(backup, ".stamp");
            boolean hasDll = false;
            File[] recoveredFiles = backup.listFiles();
            if (recoveredFiles != null) for (File item : recoveredFiles)
                if (item.isFile() && item.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".dll"))
                    hasDll = true;
            if (hasDll && backupStamp.isFile() && backupStamp.length() > 0) {
                if (!backup.renameTo(dir))
                    throw new IOException("cannot restore previous managed overrides from " + backup);
                Log.w(TAG, "restored managed overrides after interrupted replacement");
            } else {
                deleteTree(backup);
            }
        } else if (backup.exists()) {
            deleteTree(backup);
        }
        deleteTree(staging);
        if (!staging.mkdirs()) throw new IOException("cannot create " + staging);
        int dllCount = 0;
        try {
            for (String name : names) {
                File target = new File(staging, name);
                try (InputStream in = assets.open(MANAGED_OVERRIDES_ASSETS + "/" + name);
                     OutputStream out = new FileOutputStream(target)) {
                    copy(in, out);
                }
                if (!target.isFile() || target.length() == 0)
                    throw new IOException("empty managed override: " + name);
                if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".dll")) dllCount++;
            }
            if (dllCount == 0) throw new IOException("APK managed overrides contain no DLL assemblies");
            writeStamp(new File(staging, ".stamp"), apkStamp);
        } catch (IOException | RuntimeException e) {
            deleteTree(staging);
            throw e;
        }

        deleteTree(backup);
        boolean hadDir = dir.exists();
        if (hadDir && !dir.renameTo(backup)) {
            deleteTree(staging);
            throw new IOException("cannot preserve previous managed overrides " + dir);
        }
        if (!staging.renameTo(dir)) {
            if (hadDir && !backup.renameTo(dir))
                Log.e(TAG, "failed to restore previous managed overrides from " + backup);
            deleteTree(staging);
            throw new IOException("cannot install managed overrides " + staging);
        }
        if (backup.exists()) {
            try { deleteTree(backup); }
            catch (IOException e) { Log.w(TAG, "could not remove old managed override backup " + backup, e); }
        }
        Log.i(TAG, "extracted " + dllCount + " managed DLL overrides");
        com.valdroid.LauncherLog.line("native Mono overrides ready: " + dllCount + " DLLs");
        return dir;
    }

    // ---- data archive -------------------------------------------------------------------------

    // Folders and files of the Linux data dir the player must not see (or that come from the APK).
    private static boolean isExcluded(String relative) {
        return relative.startsWith("Managed/") || relative.startsWith("MonoBleedingEdge/")
                || relative.startsWith("Plugins/") || relative.startsWith("StreamingAssets/")
                || relative.equals("boot.config") || relative.equals("Resources/unity default resources")
                || relative.endsWith(".png");
    }

    private static File buildDataArchive(Context context, File dataDir, File workDir, long apkStamp) throws IOException {
        File archive = new File(workDir, "data.zip");
        File stampFile = new File(workDir, "data.zip.stamp");
        File backup = new File(workDir, "data.zip.bak");
        if (!archive.exists() && backup.isFile()) {
            if (isValidDataArchive(backup)) {
                if (!backup.renameTo(archive))
                    throw new IOException("cannot restore previous Unity data archive from " + backup);
                Log.w(TAG, "restored Unity data archive after interrupted replacement");
            } else {
                if (!backup.delete()) throw new IOException("cannot remove invalid archive backup " + backup);
            }
        } else if (backup.exists()) {
            if (!backup.delete()) Log.w(TAG, "could not remove stale archive backup " + backup);
        }
        List<String> gameFiles = new ArrayList<>();
        listFiles(dataDir, "", gameFiles);
        long stamp = apkStamp;
        for (String rel : gameFiles) {
            if (isExcluded(rel)) continue;
            File f = new File(dataDir, rel);
            stamp = stamp * 31 + f.length() * 7 + f.lastModified();
        }
        if (archive.isFile() && readStamp(stampFile) == stamp) {
            if (isValidDataArchive(archive)) return archive;
            Log.w(TAG, "cached Unity data archive is incomplete or invalid; rebuilding it");
            com.valdroid.LauncherLog.line("native data archive cache failed validation; rebuilding");
        }

        // Fail before touching the last known-good archive if the source installation is incomplete.
        for (String required : new String[] {
                "globalgamemanagers", "ScriptingAssemblies.json", "RuntimeInitializeOnLoads.json"
        }) {
            File source = new File(dataDir, required);
            if (!source.isFile() || source.length() == 0)
                throw new IOException("required Unity data file is missing or empty: " + source);
        }

        File tmp = new File(workDir, "data.zip.tmp");
        if (tmp.exists() && !tmp.delete()) throw new IOException("cannot remove stale temporary archive " + tmp);
        AssetManager assets = context.getAssets();
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(tmp))) {
            List<String> playerFiles = new ArrayList<>();
            listAssets(assets, PLAYER_ASSETS, "", playerFiles);
            if (playerFiles.isEmpty()) throw new IOException("native Unity player data assets are missing from the APK");
            for (String rel : playerFiles) {
                putStoredAsset(zip, assets, PLAYER_ASSETS + "/" + rel, "assets/bin/Data/" + rel);
            }
            for (String rel : gameFiles) {
                if (isExcluded(rel)) continue;
                File f = new File(dataDir, rel);
                if (rel.equals("ScriptingAssemblies.json")) {
                    putStored(zip, "assets/bin/Data/" + rel, addBridgeAssembly(readFile(f)));
                } else if (rel.equals("RuntimeInitializeOnLoads.json")) {
                    putStored(zip, "assets/bin/Data/" + rel, addBridgeInitializer(readFile(f)));
                } else {
                    putStoredFile(zip, "assets/bin/Data/" + rel, f);
                }
            }
        }
        if (!isValidDataArchive(tmp)) {
            if (tmp.exists()) tmp.delete();
            throw new IOException("new Unity data archive failed validation; previous archive was preserved");
        }

        // Replace transactionally: never delete the working archive until the new one is complete
        // and its ZIP directory plus required Unity entries have been checked.
        if (backup.exists() && !backup.delete()) throw new IOException("cannot remove old archive backup " + backup);
        boolean hadArchive = archive.isFile();
        if (hadArchive && !archive.renameTo(backup))
            throw new IOException("cannot preserve previous Unity data archive " + archive);
        if (!tmp.renameTo(archive)) {
            if (hadArchive && !backup.renameTo(archive))
                Log.e(TAG, "failed to restore previous Unity data archive from " + backup);
            throw new IOException("cannot install validated Unity data archive " + tmp);
        }
        if (backup.exists() && !backup.delete()) Log.w(TAG, "could not remove old archive backup " + backup);
        writeStamp(stampFile, stamp);
        Log.i(TAG, "built and validated " + archive + " (" + archive.length() / (1024 * 1024) + " MB)");
        com.valdroid.LauncherLog.line("native data archive ready: " + archive.length() / (1024 * 1024) + " MB");
        return archive;
    }

    /** Validate the ZIP directory and the minimum Unity files before mounting it as the APK. */
    static boolean isValidZipEntry(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null || entry.isDirectory() || entry.getSize() <= 0) return false;
        CRC32 crc = new CRC32();
        long bytesRead = 0;
        byte[] buffer = new byte[1 << 16];
        try (InputStream in = zip.getInputStream(entry)) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (n == 0) continue;
                crc.update(buffer, 0, n);
                bytesRead += n;
            }
        }
        return bytesRead == entry.getSize() && crc.getValue() == entry.getCrc();
    }

    private static boolean isValidDataArchive(File file) {
        if (!file.isFile() || file.length() < 1024) return false;
        String[] required = {
                "assets/bin/Data/globalgamemanagers",
                "assets/bin/Data/ScriptingAssemblies.json",
                "assets/bin/Data/RuntimeInitializeOnLoads.json"
        };
        try (ZipFile zip = new ZipFile(file)) {
            for (String name : required) {
                if (!isValidZipEntry(zip, name)) {
                    Log.w(TAG, "Unity data archive entry failed size/CRC validation: " + name);
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            Log.w(TAG, "Unity data archive validation failed: " + e);
            return false;
        }
    }

    // The bridge assembly (ValDroidBridge.dll: virtual gamepad, keyboard and mouse) is not part of the
    // game: list it and its [RuntimeInitializeOnLoadMethod] so the player loads and starts it.
    private static byte[] addBridgeAssembly(byte[] json) throws IOException {
        try {
            JSONObject root = new JSONObject(new String(json, StandardCharsets.UTF_8));
            JSONArray names = root.getJSONArray("names");
            JSONArray types = root.getJSONArray("types");
            for (int i = 0; i < names.length(); i++)
                if ("ValDroidBridge.dll".equals(names.getString(i))) return json;
            names.put("ValDroidBridge.dll");
            types.put(16);
            return root.toString().getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IOException("ScriptingAssemblies.json: " + e.getMessage(), e);
        }
    }

    private static byte[] addBridgeInitializer(byte[] json) throws IOException {
        try {
            JSONObject root = new JSONObject(new String(json, StandardCharsets.UTF_8));
            JSONArray list = root.getJSONArray("root");
            for (int i = 0; i < list.length(); i++)
                if ("ValDroidBridge".equals(list.getJSONObject(i).optString("assemblyName"))) return json;
            JSONObject entry = new JSONObject();
            entry.put("assemblyName", "ValDroidBridge");
            entry.put("nameSpace", "ValDroid");
            entry.put("className", "Bridge");
            entry.put("methodName", "Initialize");
            entry.put("loadTypes", 1); // BeforeSceneLoad
            entry.put("isUnityClass", false);
            list.put(entry);
            return root.toString().getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IOException("RuntimeInitializeOnLoads.json: " + e.getMessage(), e);
        }
    }

    /**
     * Offset of the target-platform int in a Unity SerializedFile header (format v22+), or -1 when the
     * file is not one: 48-byte header, then the unityVersion C string, then int32 target.
     */
    static int targetPlatformOffset(byte[] head, int length) {
        if (head == null || length < 64 || length > head.length) return -1;
        int version = ((head[8] & 0xff) << 24) | ((head[9] & 0xff) << 16) | ((head[10] & 0xff) << 8) | (head[11] & 0xff);
        if (version < 22 || version > 64) return -1;
        if (head[16] != 0 && head[16] != 1) return -1;
        int end = 48;
        while (end < length && end < 120 && head[end] != 0) {
            if (head[end] < 0x20 || head[end] > 0x7e) return -1; // printable, e.g. "6000.0.75f1"
            end++;
        }
        if (end == 48 || end + 5 > length || head[end] != 0) return -1;
        boolean littleEndian = head[16] == 0;
        int off = end + 1;
        int target = littleEndian
                ? (head[off] & 0xff) | ((head[off + 1] & 0xff) << 8) | ((head[off + 2] & 0xff) << 16) | ((head[off + 3] & 0xff) << 24)
                : ((head[off] & 0xff) << 24) | ((head[off + 1] & 0xff) << 16) | ((head[off + 2] & 0xff) << 8) | (head[off + 3] & 0xff);
        return target == TARGET_LINUX64 ? off : -1;
    }

    // AssetManager streams can contain large Unity player assets. STORED ZIP entries need their CRC
    // first, so read the asset twice rather than buffering the whole file in a byte[] (large transient
    // allocations were especially harmful on low-memory phones).
    private static void putStoredAsset(ZipOutputStream zip, AssetManager assets, String assetPath,
                                       String entryName) throws IOException {
        CRC32 crc = new CRC32();
        long size = 0;
        byte[] buf = new byte[1 << 16];
        try (InputStream in = assets.open(assetPath)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n == 0) continue;
                crc.update(buf, 0, n);
                size += n;
            }
        }
        // Unity may ship legitimate zero-byte placeholders (for example, mscorlib resource data).
        // ZIP STORED entries support size=0 with CRC=0; preserve the asset instead of aborting preparation.
        ZipEntry entry = new ZipEntry(entryName);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(size);
        entry.setCompressedSize(size);
        entry.setCrc(crc.getValue());
        zip.putNextEntry(entry);
        try (InputStream in = assets.open(assetPath)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n > 0) zip.write(buf, 0, n);
            }
        }
        zip.closeEntry();
    }

    // Writes a file as a STORED entry; a Linux-tagged serialized file gets its target set to Android
    // on the way (the Android player refuses any other target, "created for another build target").
    private static void putStoredFile(ZipOutputStream zip, String name, File file) throws IOException {
        byte[] head = new byte[256];
        int headLen;
        try (InputStream in = new FileInputStream(file)) {
            headLen = Math.max(0, in.read(head));
        }
        int targetOff = targetPlatformOffset(head, headLen);
        if (targetOff >= 0) {
            boolean le = head[16] == 0;
            head[targetOff] = (byte) (le ? TARGET_ANDROID : 0);
            head[targetOff + 1] = 0;
            head[targetOff + 2] = 0;
            head[targetOff + 3] = (byte) (le ? 0 : TARGET_ANDROID);
        }
        // STORED needs size and CRC before the data: one pass to checksum, one to write.
        CRC32 crc = new CRC32();
        byte[] buf = new byte[1 << 16];
        try (InputStream in = new FileInputStream(file)) {
            long pos = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                patchHead(buf, n, pos, head, headLen);
                crc.update(buf, 0, n);
                pos += n;
            }
        }
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(file.length());
        entry.setCompressedSize(file.length());
        entry.setCrc(crc.getValue());
        zip.putNextEntry(entry);
        try (InputStream in = new FileInputStream(file)) {
            long pos = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                patchHead(buf, n, pos, head, headLen);
                zip.write(buf, 0, n);
                pos += n;
            }
        }
        zip.closeEntry();
    }

    private static void patchHead(byte[] buf, int n, long pos, byte[] head, int headLen) {
        for (int i = 0; i < n && pos + i < headLen; i++) buf[i] = head[(int) (pos + i)];
    }

    private static void putStored(ZipOutputStream zip, String name, byte[] bytes) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(bytes.length);
        entry.setCompressedSize(bytes.length);
        entry.setCrc(crc.getValue());
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
    }

    // ---- Mono config ----------------------------------------------------------------------------

    // The game's etc/mono, with System.Native mapped to the libmono-native.so in the app's own
    // native libs instead of the Linux layout's $mono_libdir.
    /** Sends a library's dlopen to il2mono (libil2cpp.so); its other functions stay where they were. */
    private static final String DLOPEN_ENTRY =
            "<dllentry dll=\"libil2cpp.so\" name=\"dlopen\" target=\"il2mono_dlopen\"/>";

    private static File prepareMonoConfig(File dataDir, File workDir) throws IOException {
        File src = new File(dataDir, "MonoBleedingEdge/etc");
        File srcConfig = new File(src, "mono/config");
        if (!src.isDirectory() || !srcConfig.isFile() || srcConfig.length() == 0)
            throw new IOException("Mono runtime configuration is missing or empty: " + srcConfig);

        // Stage the complete tree so a failed copy/rewrite cannot damage the last working config.
        File dst = new File(workDir, "etc");
        File staging = new File(workDir, "etc.tmp");
        File backup = new File(workDir, "etc.bak");
        if (!dst.exists() && backup.isDirectory()) {
            File backupConfig = new File(backup, "mono/config");
            if (backupConfig.isFile() && backupConfig.length() > 0) {
                if (!backup.renameTo(dst))
                    throw new IOException("cannot restore previous Mono runtime config from " + backup);
                Log.w(TAG, "restored Mono runtime config after interrupted replacement");
            } else {
                deleteTree(backup);
            }
        } else if (backup.exists()) {
            deleteTree(backup);
        }
        if (staging.exists()) deleteTree(staging);
        try {
            copyTree(src, staging);
            File config = new File(staging, "mono/config");
            if (!config.isFile() || config.length() == 0)
                throw new IOException("failed to stage Mono runtime configuration: " + config);

            // Android uses libc.so/libdl.so/libm.so, not the Linux glibc sonames. Calls to dlopen
            // itself are routed through il2mono_dlopen for MonoMod's DynDll compatibility.
            String original = new String(readFile(config), StandardCharsets.UTF_8);
            if (!original.contains("</configuration>"))
                throw new IOException("Mono runtime config has no closing configuration element");
            String text = original
                    .replace("$mono_libdir/libmono-native.so", "libmono-native.so")
                    .replace("target=\"libc.so.6\"", "target=\"libc.so\"")
                    .replace("</configuration>",
                            "\t<dllmap dll=\"libc.so.6\" target=\"libc.so\"/>\n"
                            + "\t<dllmap dll=\"libdl.so.2\" target=\"libdl.so\">" + DLOPEN_ENTRY + "</dllmap>\n"
                            + "\t<dllmap dll=\"dl\">" + DLOPEN_ENTRY + "</dllmap>\n"
                            + "\t<dllmap dll=\"libdl\">" + DLOPEN_ENTRY + "</dllmap>\n"
                            + "\t<dllmap dll=\"libm.so.6\" target=\"libm.so\"/>\n"
                            + "\t<dllmap dll=\"libpthread.so.0\" target=\"libc.so\"/>\n"
                            // PlayFab Party asks for the Linux library name; Android ships libparty.so.
                            + "\t<dllmap dll=\"libParty.so\" target=\"libparty.so\"/>\n"
                            + "</configuration>");
            try (OutputStream out = new FileOutputStream(config)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            if (config.length() == 0 || !text.contains("dll=\"libdl.so.2\"")
                    || !text.contains("target=\"libparty.so\""))
                throw new IOException("staged Mono runtime config failed validation");

            boolean hadDst = dst.exists();
            if (hadDst && !dst.renameTo(backup))
                throw new IOException("cannot preserve previous Mono runtime config " + dst);
            if (!staging.renameTo(dst)) {
                if (hadDst && !backup.renameTo(dst))
                    Log.e(TAG, "failed to restore previous Mono runtime config from " + backup);
                throw new IOException("cannot install staged Mono runtime config " + staging);
            }
            if (backup.exists()) {
                try { deleteTree(backup); }
                catch (IOException e) { Log.w(TAG, "could not remove old Mono config backup " + backup, e); }
            }
            Log.i(TAG, "Mono runtime config prepared transactionally");
            com.valdroid.LauncherLog.line("native Mono runtime config ready");
            return dst;
        } catch (IOException | RuntimeException e) {
            try { if (staging.exists()) deleteTree(staging); }
            catch (IOException cleanup) { e.addSuppressed(cleanup); }
            throw e;
        }
    }

    // ---- small file helpers -------------------------------------------------------------------

    private static void listFiles(File dir, String prefix, List<String> out) throws IOException {
        File[] kids = dir.listFiles();
        if (kids == null) throw new IOException("cannot read Unity data directory: " + dir);
        for (File k : kids) {
            String rel = prefix + k.getName();
            if (k.isDirectory()) listFiles(k, rel + "/", out);
            else out.add(rel);
        }
    }

    private static void listAssets(AssetManager assets, String root, String prefix, List<String> out) throws IOException {
        String path = prefix.isEmpty() ? root : root + "/" + prefix.substring(0, prefix.length() - 1);
        String[] names = assets.list(path);
        if (names == null) return;
        for (String name : names) {
            String rel = prefix + name;
            String[] sub = assets.list(root + "/" + rel);
            if (sub != null && sub.length > 0) listAssets(assets, root, rel + "/", out);
            else out.add(rel);
        }
    }

    private static void copyTree(File src, File dst) throws IOException {
        if (src.isDirectory()) {
            if (!dst.isDirectory() && !dst.mkdirs()) throw new IOException("cannot create " + dst);
            File[] kids = src.listFiles();
            if (kids == null) throw new IOException("cannot read directory " + src);
            for (File k : kids) copyTree(k, new File(dst, k.getName()));
        } else if (src.isFile()) {
            File parent = dst.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs())
                throw new IOException("cannot create " + parent);
            try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
                copy(in, out);
            }
        } else {
            throw new IOException("source path is missing or unreadable: " + src);
        }
    }

    /** Delete a staged directory tree without following symlinks. */
    private static void deleteTree(File file) throws IOException {
        if (!file.exists()) return;
        if (file.isDirectory()) {
            File[] kids = file.listFiles();
            if (kids == null) throw new IOException("cannot read directory for cleanup: " + file);
            for (File kid : kids) deleteTree(kid);
        }
        if (!file.delete()) throw new IOException("cannot delete " + file);
    }

    private static byte[] readFile(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copy(in, out);
        return out.toByteArray();
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private static long readStamp(File f) {
        try {
            return Long.parseLong(new String(readFile(f), StandardCharsets.UTF_8).trim());
        } catch (Exception e) {
            return Long.MIN_VALUE;
        }
    }

    private static void writeStamp(File f, long value) throws IOException {
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(Long.toString(value).getBytes(StandardCharsets.UTF_8));
        }
    }
}
