package org.dark.shaders.util;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * File access through bootstrap-loaded JDK classes, required by Starsector's script sandbox.
 */
final class SandboxFileIO {

    private static final Class<?> FILE_CLASS;
    private static final Class<?> RANDOM_ACCESS_FILE_CLASS;
    private static final MethodHandle FILE_CONSTRUCTOR;
    private static final MethodHandle CHILD_FILE_CONSTRUCTOR;
    private static final MethodHandle GET_CANONICAL_PATH;
    private static final MethodHandle GET_PARENT;
    private static final MethodHandle GET_NAME;
    private static final MethodHandle EXISTS;
    private static final MethodHandle IS_FILE;
    private static final MethodHandle IS_DIRECTORY;
    private static final MethodHandle MKDIRS;
    private static final MethodHandle DELETE;
    private static final MethodHandle LIST_FILES;
    private static final MethodHandle LENGTH;
    private static final MethodHandle LAST_MODIFIED;
    private static final MethodHandle RANDOM_ACCESS_FILE_CONSTRUCTOR;
    private static final MethodHandle RAF_LENGTH;
    private static final MethodHandle RAF_SET_LENGTH;
    private static final MethodHandle RAF_READ_FULLY;
    private static final MethodHandle RAF_READ_FULLY_RANGE;
    private static final MethodHandle RAF_WRITE;
    private static final MethodHandle RAF_WRITE_RANGE;
    private static final MethodHandle RAF_CLOSE;
    private static final MethodHandle FILE_TO_PATH;
    private static final MethodHandle FILES_MOVE;
    private static final MethodHandle ARRAY_CONSTRUCTOR;
    private static final MethodHandle ARRAY_SETTER;
    private static final Object ATOMIC_MOVE;
    private static final Object REPLACE_EXISTING;

    static {
        try {
            final ClassLoader bootstrap = Class.class.getClassLoader();
            FILE_CLASS = Class.forName("java.io.File", false, bootstrap);
            final Class<?> fileArrayClass = Class.forName("[Ljava.io.File;", false, bootstrap);
            RANDOM_ACCESS_FILE_CLASS = Class.forName("java.io.RandomAccessFile", false, bootstrap);
            final Class<?> pathClass = Class.forName("java.nio.file.Path", false, bootstrap);
            final Class<?> filesClass = Class.forName("java.nio.file.Files", false, bootstrap);
            final Class<?> copyOptionClass = Class.forName("java.nio.file.CopyOption", false, bootstrap);
            final Class<?> copyOptionArrayClass = Class.forName(
                    "[Ljava.nio.file.CopyOption;", false, bootstrap);
            final Class<?> standardCopyOptionClass = Class.forName(
                    "java.nio.file.StandardCopyOption", false, bootstrap);
            final MethodHandles.Lookup lookup = MethodHandles.publicLookup();

            FILE_CONSTRUCTOR = lookup.findConstructor(FILE_CLASS,
                    MethodType.methodType(void.class, String.class));
            CHILD_FILE_CONSTRUCTOR = lookup.findConstructor(FILE_CLASS,
                    MethodType.methodType(void.class, String.class, String.class));
            GET_CANONICAL_PATH = lookup.findVirtual(FILE_CLASS, "getCanonicalPath",
                    MethodType.methodType(String.class));
            GET_PARENT = lookup.findVirtual(FILE_CLASS, "getParent",
                    MethodType.methodType(String.class));
            GET_NAME = lookup.findVirtual(FILE_CLASS, "getName",
                    MethodType.methodType(String.class));
            EXISTS = lookup.findVirtual(FILE_CLASS, "exists",
                    MethodType.methodType(boolean.class));
            IS_FILE = lookup.findVirtual(FILE_CLASS, "isFile",
                    MethodType.methodType(boolean.class));
            IS_DIRECTORY = lookup.findVirtual(FILE_CLASS, "isDirectory",
                    MethodType.methodType(boolean.class));
            MKDIRS = lookup.findVirtual(FILE_CLASS, "mkdirs",
                    MethodType.methodType(boolean.class));
            DELETE = lookup.findVirtual(FILE_CLASS, "delete",
                    MethodType.methodType(boolean.class));
            LIST_FILES = lookup.findVirtual(FILE_CLASS, "listFiles",
                    MethodType.methodType(fileArrayClass));
            LENGTH = lookup.findVirtual(FILE_CLASS, "length",
                    MethodType.methodType(long.class));
            LAST_MODIFIED = lookup.findVirtual(FILE_CLASS, "lastModified",
                    MethodType.methodType(long.class));
            RANDOM_ACCESS_FILE_CONSTRUCTOR = lookup.findConstructor(RANDOM_ACCESS_FILE_CLASS,
                    MethodType.methodType(void.class, String.class, String.class));
            RAF_LENGTH = lookup.findVirtual(RANDOM_ACCESS_FILE_CLASS, "length",
                    MethodType.methodType(long.class));
            RAF_SET_LENGTH = lookup.findVirtual(RANDOM_ACCESS_FILE_CLASS, "setLength",
                    MethodType.methodType(void.class, long.class));
            RAF_READ_FULLY = lookup.findVirtual(RANDOM_ACCESS_FILE_CLASS, "readFully",
                    MethodType.methodType(void.class, byte[].class));
            RAF_READ_FULLY_RANGE = lookup.findVirtual(RANDOM_ACCESS_FILE_CLASS, "readFully",
                    MethodType.methodType(void.class, byte[].class, int.class, int.class));
            RAF_WRITE = lookup.findVirtual(RANDOM_ACCESS_FILE_CLASS, "write",
                    MethodType.methodType(void.class, byte[].class));
            RAF_WRITE_RANGE = lookup.findVirtual(RANDOM_ACCESS_FILE_CLASS, "write",
                    MethodType.methodType(void.class, byte[].class, int.class, int.class));
            RAF_CLOSE = lookup.findVirtual(RANDOM_ACCESS_FILE_CLASS, "close",
                    MethodType.methodType(void.class));
            FILE_TO_PATH = lookup.findVirtual(FILE_CLASS, "toPath",
                    MethodType.methodType(pathClass));
            FILES_MOVE = lookup.findStatic(filesClass, "move",
                    MethodType.methodType(pathClass, pathClass, pathClass,
                            copyOptionArrayClass)).asFixedArity();
            ARRAY_CONSTRUCTOR = MethodHandles.arrayConstructor(copyOptionArrayClass);
            ARRAY_SETTER = MethodHandles.arrayElementSetter(copyOptionArrayClass);
            Object atomicMove = null;
            Object replaceExisting = null;
            for (Object option : standardCopyOptionClass.getEnumConstants()) {
                if ("ATOMIC_MOVE".equals(String.valueOf(option))) {
                    atomicMove = option;
                } else if ("REPLACE_EXISTING".equals(String.valueOf(option))) {
                    replaceExisting = option;
                }
            }
            if (atomicMove == null || replaceExisting == null) {
                throw new IllegalStateException("Required file move options are unavailable");
            }
            ATOMIC_MOVE = atomicMove;
            REPLACE_EXISTING = replaceExisting;
        } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private SandboxFileIO() {
    }

    static String child(String parent, String child) throws IOException {
        try {
            return (String) GET_CANONICAL_PATH.invoke(CHILD_FILE_CONSTRUCTOR.invoke(parent, child));
        } catch (Throwable e) {
            throw failure("resolve path", e);
        }
    }

    static String canonical(String path) throws IOException {
        try {
            return (String) GET_CANONICAL_PATH.invoke(FILE_CONSTRUCTOR.invoke(path));
        } catch (Throwable e) {
            throw failure("resolve canonical path", e);
        }
    }

    static String parent(String path) throws IOException {
        try {
            return (String) GET_PARENT.invoke(FILE_CONSTRUCTOR.invoke(path));
        } catch (Throwable e) {
            throw failure("resolve parent path", e);
        }
    }

    static String name(String path) throws IOException {
        try {
            return (String) GET_NAME.invoke(FILE_CONSTRUCTOR.invoke(path));
        } catch (Throwable e) {
            throw failure("resolve file name", e);
        }
    }

    static boolean exists(String path) throws IOException {
        return test(path, EXISTS, "check path");
    }

    static boolean isFile(String path) throws IOException {
        return test(path, IS_FILE, "check file");
    }

    static boolean isDirectory(String path) throws IOException {
        return test(path, IS_DIRECTORY, "check directory");
    }

    static void createDirectories(String path) throws IOException {
        if (isDirectory(path)) {
            return;
        }
        try {
            if (!((boolean) MKDIRS.invoke(FILE_CONSTRUCTOR.invoke(path))) && !isDirectory(path)) {
                throw new IOException("Could not create directory: " + path);
            }
        } catch (IOException e) {
            throw e;
        } catch (Throwable e) {
            throw failure("create directory", e);
        }
    }

    static long length(String path) throws IOException {
        return number(path, LENGTH, "read file length");
    }

    static long lastModified(String path) throws IOException {
        return number(path, LAST_MODIFIED, "read modification time");
    }

    static byte[] readAllBytes(String path) throws IOException {
        Object file = null;
        try {
            file = RANDOM_ACCESS_FILE_CONSTRUCTOR.invoke(path, "r");
            final long length = (long) RAF_LENGTH.invoke(file);
            if (length < 0 || length > Integer.MAX_VALUE) {
                throw new IOException("File is too large: " + path);
            }
            final byte[] data = new byte[Math.toIntExact(length)];
            RAF_READ_FULLY.invoke(file, data);
            return data;
        } catch (IOException e) {
            throw e;
        } catch (Throwable e) {
            throw failure("read file", e);
        } finally {
            close(file);
        }
    }

    static ByteBuffer readDirect(String path, MessageDigest digest) throws IOException {
        Object file = null;
        try {
            file = RANDOM_ACCESS_FILE_CONSTRUCTOR.invoke(path, "r");
            final long length = (long) RAF_LENGTH.invoke(file);
            if (length < 0 || length > Integer.MAX_VALUE) {
                throw new IOException("File is too large: " + path);
            }
            final ByteBuffer data = ByteBuffer.allocateDirect(Math.toIntExact(length));
            final byte[] chunk = new byte[64 * 1024];
            int remaining = Math.toIntExact(length);
            while (remaining > 0) {
                final int count = Math.min(remaining, chunk.length);
                RAF_READ_FULLY_RANGE.invoke(file, chunk, 0, count);
                data.put(chunk, 0, count);
                if (digest != null) {
                    digest.update(chunk, 0, count);
                }
                remaining -= count;
            }
            data.flip();
            return data;
        } catch (IOException e) {
            throw e;
        } catch (OutOfMemoryError e) {
            throw new IOException("File is too large to load: " + path, e);
        } catch (Throwable e) {
            throw failure("read file", e);
        } finally {
            close(file);
        }
    }

    static void writeAtomic(String path, byte[] data) throws IOException {
        final String parent = parent(path);
        if (parent == null) {
            throw new IOException("File has no parent directory: " + path);
        }
        createDirectories(parent);
        final String part = path + ".part";
        Object file = null;
        Throwable writeFailure = null;
        try {
            file = RANDOM_ACCESS_FILE_CONSTRUCTOR.invoke(part, "rw");
            RAF_SET_LENGTH.invoke(file, 0L);
            RAF_WRITE.invoke(file, data);
        } catch (Throwable e) {
            writeFailure = e;
        } finally {
            close(file);
        }
        if (writeFailure != null) {
            try {
                deleteIfExists(part);
            } catch (IOException cleanupFailure) {
                writeFailure.addSuppressed(cleanupFailure);
            }
            throw failure("write file", writeFailure);
        }
        try {
            move(part, path, true);
        } catch (IOException e) {
            deleteIfExists(part);
            throw e;
        }
    }

    static byte[] writeAtomic(String path, ByteBuffer[] buffers, MessageDigest digest)
            throws IOException {
        final String parent = parent(path);
        if (parent == null) {
            throw new IOException("File has no parent directory: " + path);
        }
        createDirectories(parent);
        final String part = path + ".part";
        Object file = null;
        Throwable writeFailure = null;
        try {
            file = RANDOM_ACCESS_FILE_CONSTRUCTOR.invoke(part, "rw");
            RAF_SET_LENGTH.invoke(file, 0L);
            final byte[] chunk = new byte[64 * 1024];
            for (ByteBuffer source : buffers) {
                final ByteBuffer data = source.duplicate();
                while (data.hasRemaining()) {
                    final int count = Math.min(data.remaining(), chunk.length);
                    data.get(chunk, 0, count);
                    RAF_WRITE_RANGE.invoke(file, chunk, 0, count);
                    digest.update(chunk, 0, count);
                }
            }
        } catch (Throwable e) {
            writeFailure = e;
        } finally {
            close(file);
        }
        if (writeFailure != null) {
            try {
                deleteIfExists(part);
            } catch (IOException cleanupFailure) {
                writeFailure.addSuppressed(cleanupFailure);
            }
            throw failure("write file", writeFailure);
        }
        try {
            move(part, path, true);
            return digest.digest();
        } catch (IOException e) {
            deleteIfExists(part);
            throw e;
        }
    }

    static void move(String source, String target, boolean replace) throws IOException {
        try {
            final Object sourcePath = FILE_TO_PATH.invoke(FILE_CONSTRUCTOR.invoke(source));
            final Object targetPath = FILE_TO_PATH.invoke(FILE_CONSTRUCTOR.invoke(target));
            Object options = ARRAY_CONSTRUCTOR.invoke(replace ? 2 : 1);
            ARRAY_SETTER.invoke(options, 0, ATOMIC_MOVE);
            if (replace) {
                ARRAY_SETTER.invoke(options, 1, REPLACE_EXISTING);
            }
            try {
                FILES_MOVE.invoke(sourcePath, targetPath, options);
            } catch (Throwable atomicFailure) {
                options = ARRAY_CONSTRUCTOR.invoke(replace ? 1 : 0);
                if (replace) {
                    ARRAY_SETTER.invoke(options, 0, REPLACE_EXISTING);
                }
                FILES_MOVE.invoke(sourcePath, targetPath, options);
            }
        } catch (Throwable e) {
            throw failure("move file", e);
        }
    }

    static void deleteIfExists(String path) throws IOException {
        if (!exists(path)) {
            return;
        }
        try {
            if (!((boolean) DELETE.invoke(FILE_CONSTRUCTOR.invoke(path))) && exists(path)) {
                throw new IOException("Could not delete file: " + path);
            }
        } catch (IOException e) {
            throw e;
        } catch (Throwable e) {
            throw failure("delete file", e);
        }
    }

    static List<String> list(String directory) throws IOException {
        final List<String> result = new ArrayList<>();
        if (!isDirectory(directory)) {
            return result;
        }
        try {
            final Object[] files = (Object[]) LIST_FILES.invoke(FILE_CONSTRUCTOR.invoke(directory));
            if (files != null) {
                for (Object file : files) {
                    result.add((String) GET_CANONICAL_PATH.invoke(file));
                }
            }
            return result;
        } catch (Throwable e) {
            throw failure("list directory", e);
        }
    }

    static boolean isWithin(String path, String directory) throws IOException {
        final String canonicalPath = canonical(path);
        final String canonicalDirectory = canonical(directory);
        if (canonicalPath.equals(canonicalDirectory)) {
            return true;
        }
        final String separator = System.getProperty("file.separator", "/");
        return canonicalPath.startsWith(canonicalDirectory + separator);
    }

    private static boolean test(String path, MethodHandle operation, String action)
            throws IOException {
        try {
            return (boolean) operation.invoke(FILE_CONSTRUCTOR.invoke(path));
        } catch (Throwable e) {
            throw failure(action, e);
        }
    }

    private static long number(String path, MethodHandle operation, String action)
            throws IOException {
        try {
            return (long) operation.invoke(FILE_CONSTRUCTOR.invoke(path));
        } catch (Throwable e) {
            throw failure(action, e);
        }
    }

    private static void close(Object file) {
        if (file != null) {
            try {
                RAF_CLOSE.invoke(file);
            } catch (Throwable ignored) {
            }
        }
    }

    private static IOException failure(String action, Throwable cause) {
        final Throwable actual = cause.getCause() == null ? cause : cause.getCause();
        return new IOException("Could not " + action + ": " + actual.getMessage(), actual);
    }
}
