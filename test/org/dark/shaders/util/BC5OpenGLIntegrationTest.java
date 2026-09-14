package org.dark.shaders.util;

import java.nio.ByteBuffer;
import org.lwjgl.BufferUtils;
import org.lwjgl.LWJGLException;
import org.lwjgl.opengl.ARBTextureCompressionRGTC;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.EXTFramebufferObject;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GLContext;
import org.lwjgl.opengl.Pbuffer;
import org.lwjgl.opengl.PixelFormat;

/**
 * Headless OpenGL acceptance test. It requires an RGTC-capable compatibility
 * context (Xvfb + Mesa is sufficient on Linux).
 */
public final class BC5OpenGLIntegrationTest {

    private static final int SIZE = 4;
    private static final int ATLAS_SIZE = 8;
    private static final float UV_MIN = 0.25f;
    private static final float UV_MAX = 0.75f;
    private static final int MAX_CHANNEL_ERROR = 3;
    private static Pbuffer context;

    private BC5OpenGLIntegrationTest() {
    }

    public static void main(String[] args) throws Exception {
        try {
            context = new Pbuffer(16, 16, new PixelFormat(8, 0, 0), null, null);
            context.makeCurrent();
            final ContextCapabilities capabilities = GLContext.getCapabilities();
            if (!capabilities.OpenGL30 && !capabilities.GL_ARB_texture_compression_rgtc) {
                throw new AssertionError("OpenGL RGTC support is required");
            }
            runComparison();
            System.out.println("BC5OpenGLIntegrationTest: PASS (3 mip uploads, "
                    + "compressed-size checks, rendered RGBA max error "
                    + MAX_CHANNEL_ERROR + ")");
        } finally {
            if (context != null) {
                context.destroy();
            }
        }
    }

    private static void runComparison() throws LWJGLException {
        final int pngTexture = createPngTexture();
        final int bc5Texture = createBc5Texture();
        final int alphaTexture = createAlphaTexture();
        final int renderTexture = createRenderTarget();
        final int framebuffer = EXTFramebufferObject.glGenFramebuffersEXT();
        EXTFramebufferObject.glBindFramebufferEXT(
                EXTFramebufferObject.GL_FRAMEBUFFER_EXT, framebuffer);
        EXTFramebufferObject.glFramebufferTexture2DEXT(
                EXTFramebufferObject.GL_FRAMEBUFFER_EXT,
                EXTFramebufferObject.GL_COLOR_ATTACHMENT0_EXT,
                GL11.GL_TEXTURE_2D, renderTexture, 0);
        check(EXTFramebufferObject.glCheckFramebufferStatusEXT(
                EXTFramebufferObject.GL_FRAMEBUFFER_EXT)
                == EXTFramebufferObject.GL_FRAMEBUFFER_COMPLETE_EXT, "framebuffer");

        final int program = createProgram();
        try {
            final byte[] png = render(program, pngTexture, alphaTexture, false);
            final byte[] bc5 = render(program, bc5Texture, alphaTexture, true);
            int maximumError = 0;
            for (int i = 0; i < png.length; i++) {
                maximumError = Math.max(maximumError,
                        Math.abs((png[i] & 0xff) - (bc5[i] & 0xff)));
            }
            check(maximumError <= MAX_CHANNEL_ERROR,
                    "rendered PNG/BC5 maximum channel error was " + maximumError);
            check(GL11.glGetError() == GL11.GL_NO_ERROR, "OpenGL error");
        } finally {
            GL20.glDeleteProgram(program);
            GL11.glDeleteTextures(pngTexture);
            GL11.glDeleteTextures(bc5Texture);
            GL11.glDeleteTextures(alphaTexture);
            GL11.glDeleteTextures(renderTexture);
            EXTFramebufferObject.glDeleteFramebuffersEXT(framebuffer);
        }
    }

    private static int createPngTexture() {
        final ByteBuffer pixels = BufferUtils.createByteBuffer(ATLAS_SIZE * ATLAS_SIZE * 4);
        for (int y = 0; y < ATLAS_SIZE; y++) {
            for (int x = 0; x < ATLAS_SIZE; x++) {
                final boolean inside = x >= 2 && x < 6 && y >= 2 && y < 6;
                final int index = (y - 2) * SIZE + (x - 2);
                pixels.put((byte) (inside ? 128 : 0))
                        .put((byte) (inside ? 128 : 0))
                        .put((byte) (inside ? 255 : 0))
                        .put((byte) (inside && (index & 1) == 0 ? 255 : inside ? 64 : 0));
            }
        }
        pixels.flip();
        return createRgbaTexture(ATLAS_SIZE, ATLAS_SIZE, pixels);
    }

    private static int createAlphaTexture() {
        final ByteBuffer pixels = BufferUtils.createByteBuffer(ATLAS_SIZE * ATLAS_SIZE * 4);
        for (int y = 0; y < ATLAS_SIZE; y++) {
            for (int x = 0; x < ATLAS_SIZE; x++) {
                final boolean inside = x >= 2 && x < 6 && y >= 2 && y < 6;
                final int index = (y - 2) * SIZE + (x - 2);
                final byte alpha = (byte) (inside && (index & 1) == 0 ? 255
                        : inside ? 64 : 0);
                pixels.put((byte) 255).put((byte) 255).put((byte) 255).put(alpha);
            }
        }
        pixels.flip();
        return createRgbaTexture(ATLAS_SIZE, ATLAS_SIZE, pixels);
    }

    private static int createRgbaTexture(int width, int height, ByteBuffer pixels) {
        final int texture = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0,
                GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
        return texture;
    }

    private static int createBc5Texture() {
        final int texture = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 2);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER,
                GL11.GL_NEAREST_MIPMAP_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        for (int mip = 0; mip < 3; mip++) {
            final ByteBuffer block = BufferUtils.createByteBuffer(16);
            block.put((byte) 128).put((byte) 128);
            for (int i = 0; i < 6; i++) block.put((byte) 0);
            block.put((byte) 128).put((byte) 128);
            for (int i = 0; i < 6; i++) block.put((byte) 0);
            block.flip();
            final int dimension = Math.max(1, SIZE >> mip);
            GL13.glCompressedTexImage2D(GL11.GL_TEXTURE_2D, mip,
                    ARBTextureCompressionRGTC.GL_COMPRESSED_RG_RGTC2,
                    dimension, dimension, 0, block);
            check(GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, mip,
                    GL13.GL_TEXTURE_COMPRESSED) == GL11.GL_TRUE,
                    "mip " + mip + " is compressed");
            check(GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, mip,
                    GL13.GL_TEXTURE_COMPRESSED_IMAGE_SIZE) == 16,
                    "mip " + mip + " compressed size");
        }
        return texture;
    }

    private static int createRenderTarget() {
        return createRgbaTexture(SIZE, SIZE, null);
    }

    private static byte[] render(int program, int normalTexture, int alphaTexture,
            boolean bc5) {
        GL20.glUseProgram(program);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, normalTexture);
        GL20.glUniform1i(GL20.glGetUniformLocation(program, "normalTex"), 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, alphaTexture);
        GL20.glUniform1i(GL20.glGetUniformLocation(program, "alphaTex"), 1);
        GL20.glUniform1i(GL20.glGetUniformLocation(program, "bc5Normal"), bc5 ? 1 : 0);
        GL20.glUniform4f(GL20.glGetUniformLocation(program, "bc5Uv"),
                UV_MIN, UV_MIN, UV_MAX - UV_MIN, UV_MAX - UV_MIN);
        GL11.glViewport(0, 0, SIZE, SIZE);
        GL11.glBegin(GL11.GL_QUADS);
        GL11.glTexCoord2f(UV_MIN, UV_MIN); GL11.glVertex2f(-1, -1);
        GL11.glTexCoord2f(UV_MAX, UV_MIN); GL11.glVertex2f(1, -1);
        GL11.glTexCoord2f(UV_MAX, UV_MAX); GL11.glVertex2f(1, 1);
        GL11.glTexCoord2f(UV_MIN, UV_MAX); GL11.glVertex2f(-1, 1);
        GL11.glEnd();
        GL20.glUseProgram(0);
        final ByteBuffer pixels = BufferUtils.createByteBuffer(SIZE * SIZE * 4);
        GL11.glReadPixels(0, 0, SIZE, SIZE, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
        final byte[] result = new byte[pixels.remaining()];
        pixels.get(result);
        return result;
    }

    private static int createProgram() {
        final int vertex = compile(GL20.GL_VERTEX_SHADER,
                "#version 120\nvarying vec2 uv; void main(){uv=gl_MultiTexCoord0.xy;"
                + "gl_Position=gl_Vertex;}");
        final int fragment = compile(GL20.GL_FRAGMENT_SHADER,
                "#version 120\nuniform sampler2D normalTex; uniform sampler2D alphaTex;"
                + "uniform bool bc5Normal; uniform vec4 bc5Uv; varying vec2 uv; void main(){"
                + "vec2 normalUv=(uv-bc5Uv.xy)/bc5Uv.zw;"
                + "vec4 n=texture2D(normalTex,bc5Normal?normalUv:uv); float a=bc5Normal?"
                + "texture2D(alphaTex,uv).a:n.a; vec3 v=bc5Normal?"
                + "vec3(n.rg,sqrt(max(0.0,1.0-dot(n.rg*2.0-1.0,n.rg*2.0-1.0)))):"
                + "n.rgb; gl_FragColor=vec4(v,a);}");
        final int program = GL20.glCreateProgram();
        GL20.glAttachShader(program, vertex);
        GL20.glAttachShader(program, fragment);
        GL20.glLinkProgram(program);
        check(GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == GL11.GL_TRUE,
                "shader link: " + GL20.glGetProgramInfoLog(program, 4096));
        GL20.glDeleteShader(vertex);
        GL20.glDeleteShader(fragment);
        return program;
    }

    private static int compile(int type, String source) {
        final int shader = GL20.glCreateShader(type);
        GL20.glShaderSource(shader, source);
        GL20.glCompileShader(shader);
        check(GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == GL11.GL_TRUE,
                "shader compile: " + GL20.glGetShaderInfoLog(shader, 4096));
        return shader;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
