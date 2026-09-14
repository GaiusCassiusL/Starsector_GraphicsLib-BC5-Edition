package org.dark.shaders.util;

import com.fs.starfarer.api.Global;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Locale;
import org.apache.log4j.Level;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GLContext;

public final class BC5Capabilities {

    private static final String ENCODER_CLASS = "org.dark.shaders.util.BC5Encoder";
    private static boolean checked;
    private static boolean available;
    private static String unavailableReason;
    private static boolean warned;

    private BC5Capabilities() {
    }

    public static NormalCacheFormat select(NormalCacheFormat requested) {
        if (requested == null || requested == NormalCacheFormat.PNG) {
            return NormalCacheFormat.PNG;
        }
        final boolean nativeAvailable = isAvailable();
        if (nativeAvailable) {
            return selectAvailable(requested, true);
        }
        if (requested == NormalCacheFormat.BC5 && !warned) {
            warned = true;
            Global.getLogger(BC5Capabilities.class).log(Level.WARN,
                    "BC5 normal cache unavailable (" + unavailableReason + "); using PNG.");
        }
        return NormalCacheFormat.PNG;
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
        final File nativeLibrary = getPackagedNativeLibrary();
        if (nativeLibrary == null) {
            if (unavailableReason == null) {
                unavailableReason = "unsupported operating system or architecture";
            }
            return false;
        }
        if (!nativeLibrary.isFile()) {
            unavailableReason = "packaged native library is not installed";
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
            final Class<?> encoder = Class.forName(ENCODER_CLASS, true,
                    BC5Capabilities.class.getClassLoader());
            final Method load = encoder.getDeclaredMethod("loadNativeLibrary", File.class);
            final Method selfTest = encoder.getDeclaredMethod("selfTest");
            if (!Boolean.TRUE.equals(load.invoke(null, nativeLibrary.getCanonicalFile()))) {
                final Method getLastError = encoder.getDeclaredMethod("getLastError");
                unavailableReason = String.valueOf(getLastError.invoke(null));
                return false;
            }
            if (!Boolean.TRUE.equals(selfTest.invoke(null))) {
                unavailableReason = "native encoder self-test failed";
                return false;
            }
            unavailableReason = null;
            return true;
        } catch (ClassNotFoundException | NoSuchMethodException e) {
            unavailableReason = "native encoder support is not installed";
        } catch (InvocationTargetException e) {
            unavailableReason = "native encoder initialization failed";
        } catch (ReflectiveOperationException | LinkageError | RuntimeException | java.io.IOException e) {
            unavailableReason = "native encoder could not be initialized";
        }
        return false;
    }

    private static File getPackagedNativeLibrary() {
        final String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        final String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if (!arch.equals("amd64") && !arch.equals("x86_64")) {
            return null;
        }

        final String relativePath;
        if (os.startsWith("windows")) {
            relativePath = "native" + File.separator + "windows-x86_64" + File.separator + "graphicslib_bc5.dll";
        } else if (os.startsWith("linux")) {
            relativePath = "native" + File.separator + "linux-x86_64" + File.separator + "libgraphicslib_bc5.so";
        } else {
            return null;
        }

        try {
            final String modPath = Global.getSettings().getModManager().getModSpec("shaderLib").getPath();
            return new File(modPath, relativePath).getCanonicalFile();
        } catch (RuntimeException | java.io.IOException e) {
            unavailableReason = "GraphicsLib installation path is unavailable";
            return null;
        }
    }
}
