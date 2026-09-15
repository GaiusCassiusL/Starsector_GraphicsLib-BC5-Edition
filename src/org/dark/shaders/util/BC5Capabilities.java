package org.dark.shaders.util;

import com.fs.starfarer.api.Global;
import java.io.IOException;
import java.util.Locale;
import org.apache.log4j.Level;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GLContext;

public final class BC5Capabilities {

    private static boolean checked;
    private static boolean available;
    private static String unavailableReason;
    private static boolean warned;
    private static boolean selectionLogged;

    private BC5Capabilities() {
    }

    public static NormalCacheFormat select(NormalCacheFormat requested) {
        if (requested == null || requested == NormalCacheFormat.PNG) {
            logSelection(requested == null ? NormalCacheFormat.PNG : requested,
                    NormalCacheFormat.PNG, null);
            return NormalCacheFormat.PNG;
        }
        final boolean nativeAvailable = isAvailable();
        if (nativeAvailable) {
            logSelection(requested, NormalCacheFormat.BC5, null);
            return NormalCacheFormat.BC5;
        }
        if (!warned) {
            warned = true;
            Global.getLogger(BC5Capabilities.class).log(
                    requested == NormalCacheFormat.BC5 ? Level.WARN : Level.INFO,
                    "BC5 normal cache unavailable (" + unavailableReason + "); using PNG.");
        }
        logSelection(requested, NormalCacheFormat.PNG, unavailableReason);
        return NormalCacheFormat.PNG;
    }

    public static synchronized void disableForSession(String reason) {
        checked = true;
        available = false;
        unavailableReason = reason == null || reason.isEmpty()
                ? "native encoder failed during cache generation" : reason;
        if (!warned) {
            warned = true;
            Global.getLogger(BC5Capabilities.class).log(Level.WARN,
                    "Disabling BC5 normal cache for this launch (" + unavailableReason
                    + "); using PNG.");
        }
    }

    private static void logSelection(NormalCacheFormat requested,
            NormalCacheFormat selected, String reason) {
        if (selectionLogged) {
            return;
        }
        selectionLogged = true;
        final String detail = reason == null ? "" : " (" + reason + ")";
        Global.getLogger(BC5Capabilities.class).log(Level.INFO,
                "Normal cache format: requested " + requested + ", selected " + selected
                + detail + ".");
    }

    static NormalCacheFormat selectAvailable(NormalCacheFormat requested,
            boolean nativeAvailable) {
        return requested != null && requested != NormalCacheFormat.PNG && nativeAvailable
                ? NormalCacheFormat.BC5 : NormalCacheFormat.PNG;
    }

    public static synchronized boolean isAvailable() {
        if (!checked) {
            checked = true;
            available = checkAvailability();
        }
        return available;
    }

    public static String getUnavailableReason() {
        isAvailable();
        return unavailableReason;
    }

    private static boolean checkAvailability() {
        final String nativeLibrary = getPackagedNativeLibrary();
        if (nativeLibrary == null) {
            if (unavailableReason == null) {
                unavailableReason = "unsupported operating system or architecture";
            }
            return false;
        }
        try {
            if (!SandboxFileIO.isFile(nativeLibrary)) {
                unavailableReason = "packaged native library is not installed";
                return false;
            }
        } catch (IOException | RuntimeException e) {
            unavailableReason = "packaged native library could not be inspected";
            return false;
        }

        final ContextCapabilities capabilities;
        try {
            capabilities = GLContext.getCapabilities();
        } catch (RuntimeException e) {
            unavailableReason = "no current OpenGL context";
            return false;
        }
        if (!capabilities.OpenGL30 && !capabilities.GL_ARB_texture_compression_rgtc) {
            unavailableReason = "OpenGL RGTC compression is not supported";
            return false;
        }

        try {
            if (!BC5Encoder.loadNativeLibrary(nativeLibrary)) {
                unavailableReason = BC5Encoder.getLastError();
                return false;
            }
            if (!BC5Encoder.selfTest()) {
                unavailableReason = "native encoder self-test failed";
                return false;
            }
            unavailableReason = null;
            return true;
        } catch (LinkageError | RuntimeException e) {
            unavailableReason = "native encoder could not be initialized";
        }
        return false;
    }

    private static String getPackagedNativeLibrary() {
        final String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        final String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if (!arch.equals("amd64") && !arch.equals("x86_64")) {
            return null;
        }

        final String relativePath;
        if (os.startsWith("windows")) {
            relativePath = "native/windows-x86_64/graphicslib_bc5.dll";
        } else if (os.startsWith("linux")) {
            relativePath = "native/linux-x86_64/libgraphicslib_bc5.so";
        } else {
            return null;
        }

        try {
            final String modPath = Global.getSettings().getModManager().getModSpec("shaderLib").getPath();
            return SandboxFileIO.child(modPath, relativePath);
        } catch (RuntimeException | IOException e) {
            unavailableReason = "GraphicsLib installation path is unavailable";
            return null;
        }
    }
}
