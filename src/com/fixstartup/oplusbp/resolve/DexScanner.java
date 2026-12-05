package com.fixstartup.oplusbp.resolve;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 极简 DEX 解析器：只读出类、方法、字段的名字与签名，不加载任何类。
 *
 * <p>用途：当 DexKit 的 native 库加载失败（或未打包）时，仍然能按签名结构在
 * {@code /system/framework/*services*.jar} 里找到被改名/混淆的 hook 目标。
 * 只依赖 {@code java.util.zip} 与 {@code java.nio}，因此可以在桌面 JVM 上直接单测。
 */
public final class DexScanner {

    private DexScanner() {
    }

    /** 一个方法的名字与签名。 */
    public static final class MethodInfo {
        public final String name;
        public final String[] paramTypes;
        public final String returnType;
        public final int accessFlags;

        MethodInfo(String name, String[] paramTypes, String returnType, int accessFlags) {
            this.name = name;
            this.paramTypes = paramTypes;
            this.returnType = returnType;
            this.accessFlags = accessFlags;
        }

        public boolean returnsBoolean() {
            return "Z".equals(returnType);
        }

        public int paramCount() {
            return paramTypes.length;
        }

        public boolean hasStringParam() {
            for (String type : paramTypes) {
                if ("Ljava/lang/String;".equals(type)) {
                    return true;
                }
            }
            return false;
        }

        /** DEX 风格的 proto，例如 {@code (Landroid/content/Context;Ljava/lang/String;)Z}。 */
        public String proto() {
            StringBuilder sb = new StringBuilder("(");
            for (String type : paramTypes) {
                sb.append(type);
            }
            return sb.append(')').append(returnType).toString();
        }

        @Override
        public String toString() {
            return name + proto();
        }
    }

    /** 一个字段的名字与类型。 */
    public static final class FieldInfo {
        public final String name;
        public final String type;
        public final int accessFlags;

        FieldInfo(String name, String type, int accessFlags) {
            this.name = name;
            this.type = type;
            this.accessFlags = accessFlags;
        }
    }

    /** 一个类定义。 */
    public static final class ClassInfo {
        public final String descriptor;
        public final String superDescriptor;
        public final List<MethodInfo> methods;
        public final List<FieldInfo> fields;

        ClassInfo(String descriptor, String superDescriptor,
                  List<MethodInfo> methods, List<FieldInfo> fields) {
            this.descriptor = descriptor;
            this.superDescriptor = superDescriptor;
            this.methods = Collections.unmodifiableList(methods);
            this.fields = Collections.unmodifiableList(fields);
        }

        /** 点号形式类名，如 com.android.server.am.OplusBootPressureHolder。 */
        public String javaName() {
            return className(descriptor);
        }

        public boolean hasMethod(String name) {
            for (MethodInfo method : methods) {
                if (method.name.equals(name)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public String toString() {
            return javaName() + " (" + methods.size() + " methods)";
        }
    }

    /** 把 DEX 描述符（Lcom/x/Y; 或 [I）转成点号类名。 */
    public static String className(String descriptor) {
        if (descriptor == null) {
            return null;
        }
        int end = descriptor.length();
        if (end > 1 && descriptor.charAt(end - 1) == ';') {
            end--;
        }
        int start = descriptor.indexOf('L') == 0 ? 1 : 0;
        return descriptor.substring(start, end).replace('/', '.');
    }

    /**
     * 解析一个 .dex / .apk / .jar / .zip：读取其中所有顶层 {@code *.dex}。
     * 单个 dex 损坏时跳过，不影响其它 dex。
     */
    public static List<ClassInfo> scanContainer(File file) throws IOException {
        List<ClassInfo> out = new ArrayList<>();
        String name = file.getName().toLowerCase(Locale.ROOT);
        if (name.endsWith(".dex")) {
            out.addAll(scanDex(readFile(file)));
            return out;
        }
        try (ZipFile zip = new ZipFile(file)) {
            List<? extends ZipEntry> entries = Collections.list(zip.entries());
            for (ZipEntry entry : entries) {
                String entryName = entry.getName();
                if (entry.isDirectory() || entryName.indexOf('/') >= 0
                        || !entryName.toLowerCase(Locale.ROOT).endsWith(".dex")) {
                    continue;
                }
                try {
                    out.addAll(scanDex(readEntry(zip, entry)));
                } catch (RuntimeException ignored) {
                    // 单个 dex 结构异常时继续解析其它 dex
                }
            }
        }
        return out;
    }

    /** 解析一段 dex 字节。 */
    public static List<ClassInfo> scanDex(byte[] dex) {
        return new Parser(dex).classes();
    }

    private static byte[] readFile(File file) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(file.length(), 1 << 26));
        try (InputStream in = new java.io.FileInputStream(file)) {
            copy(in, out);
        }
        return out.toByteArray();
    }

    private static byte[] readEntry(ZipFile zip, ZipEntry entry) throws IOException {
        long size = entry.getSize();
        ByteArrayOutputStream out = new ByteArrayOutputStream(size > 0 ? (int) size : 8192);
        try (InputStream in = zip.getInputStream(entry)) {
            copy(in, out);
        }
        return out.toByteArray();
    }

    private static void copy(InputStream in, ByteArrayOutputStream out) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
    }

    /** 解析游标。 */
    private static final class Cursor {
        int pos;

        Cursor(int pos) {
            this.pos = pos;
        }
    }

    private static final class Parser {

        private final ByteBuffer buf;
        private final String[] stringCache;

        private final int stringIdsSize;
        private final int stringIdsOff;
        private final int typeIdsSize;
        private final int typeIdsOff;
        private final int protoIdsOff;
        private final int methodIdsSize;
        private final int methodIdsOff;
        private final int fieldIdsOff;
        private final int classDefsSize;
        private final int classDefsOff;

        Parser(byte[] dex) {
            if (dex == null || dex.length < 0x70
                    || dex[0] != 'd' || dex[1] != 'e' || dex[2] != 'x' || dex[3] != '\n') {
                throw new IllegalArgumentException("not a dex file");
            }
            this.buf = ByteBuffer.wrap(dex).order(ByteOrder.LITTLE_ENDIAN);
            this.stringIdsSize = buf.getInt(0x38);
            this.stringIdsOff = buf.getInt(0x3C);
            this.typeIdsSize = buf.getInt(0x40);
            this.typeIdsOff = buf.getInt(0x44);
            this.protoIdsOff = buf.getInt(0x4C);
            this.fieldIdsOff = buf.getInt(0x54);
            this.methodIdsSize = buf.getInt(0x58);
            this.methodIdsOff = buf.getInt(0x5C);
            this.classDefsSize = buf.getInt(0x60);
            this.classDefsOff = buf.getInt(0x64);
            this.stringCache = new String[Math.max(stringIdsSize, 0)];
        }

        List<ClassInfo> classes() {
            List<ClassInfo> out = new ArrayList<>(Math.max(classDefsSize, 0));
            for (int i = 0; i < classDefsSize; i++) {
                int base = classDefsOff + 32 * i;
                int classIdx = buf.getInt(base);
                int superIdx = buf.getInt(base + 8);
                int classDataOff = buf.getInt(base + 24);

                List<MethodInfo> methods = new ArrayList<>();
                List<FieldInfo> fields = new ArrayList<>();
                String descriptor = typeDesc(classIdx);
                if (descriptor == null || descriptor.isEmpty()) {
                    continue;
                }
                if (classDataOff != 0) {
                    readClassData(classDataOff, methods, fields);
                }
                String superDescriptor = (superIdx == -1) ? null : typeDesc(superIdx);
                out.add(new ClassInfo(descriptor, superDescriptor, methods, fields));
            }
            return out;
        }

        private void readClassData(int classDataOff, List<MethodInfo> methods, List<FieldInfo> fields) {
            Cursor cursor = new Cursor(classDataOff);
            int staticFields = uleb(cursor);
            int instanceFields = uleb(cursor);
            int directMethods = uleb(cursor);
            int virtualMethods = uleb(cursor);

            for (int group = 0; group < 2; group++) {
                int count = group == 0 ? staticFields : instanceFields;
                int index = 0;
                for (int i = 0; i < count; i++) {
                    index += uleb(cursor);
                    int accessFlags = uleb(cursor);
                    FieldInfo field = fieldInfo(index, accessFlags);
                    if (field != null) {
                        fields.add(field);
                    }
                }
            }

            for (int group = 0; group < 2; group++) {
                int count = group == 0 ? directMethods : virtualMethods;
                int index = 0;
                for (int i = 0; i < count; i++) {
                    index += uleb(cursor);
                    int accessFlags = uleb(cursor);
                    uleb(cursor); // code_off，不影响签名
                    MethodInfo method = methodInfo(index, accessFlags);
                    if (method != null) {
                        methods.add(method);
                    }
                }
            }
        }

        private MethodInfo methodInfo(int methodIdx, int accessFlags) {
            if (methodIdx < 0 || methodIdx >= methodIdsSize) {
                return null;
            }
            int base = methodIdsOff + 8 * methodIdx;
            int protoIdx = buf.getShort(base + 2) & 0xFFFF;
            int nameIdx = buf.getInt(base + 4);
            String name = string(nameIdx);
            int protoBase = protoIdsOff + 12 * protoIdx;
            int returnTypeIdx = buf.getInt(protoBase + 4);
            int parametersOff = buf.getInt(protoBase + 8);
            String returnType = typeDesc(returnTypeIdx);
            if (name == null || returnType == null) {
                return null;
            }
            String[] params;
            if (parametersOff == 0) {
                params = new String[0];
            } else {
                int count = buf.getInt(parametersOff);
                params = new String[Math.max(count, 0)];
                for (int i = 0; i < params.length; i++) {
                    int typeIdx = buf.getShort(parametersOff + 4 + 2 * i) & 0xFFFF;
                    params[i] = typeDesc(typeIdx);
                }
            }
            return new MethodInfo(name, params, returnType, accessFlags);
        }

        private FieldInfo fieldInfo(int fieldIdx, int accessFlags) {
            int base = fieldIdsOff + 8 * fieldIdx;
            int typeIdx = buf.getShort(base + 2) & 0xFFFF;
            int nameIdx = buf.getInt(base + 4);
            String name = string(nameIdx);
            String type = typeDesc(typeIdx);
            if (name == null || type == null) {
                return null;
            }
            return new FieldInfo(name, type, accessFlags);
        }

        private String typeDesc(int typeIdx) {
            if (typeIdx < 0 || typeIdx >= typeIdsSize) {
                return null;
            }
            int stringIdx = buf.getInt(typeIdsOff + 4 * typeIdx);
            return string(stringIdx);
        }

        private String string(int stringIdx) {
            if (stringIdx < 0) {
                return null;
            }
            if (stringIdx < stringCache.length) {
                String cached = stringCache[stringIdx];
                if (cached != null) {
                    return cached;
                }
            }
            int dataOff = buf.getInt(stringIdsOff + 4 * stringIdx);
            Cursor cursor = new Cursor(dataOff);
            uleb(cursor); // UTF-16 长度，解码时用不上
            int start = cursor.pos;
            int end = start;
            while (end < buf.capacity() && buf.get(end) != 0) {
                end++;
            }
            String value = new String(buf.array(), start, end - start, StandardCharsets.UTF_8);
            if (stringIdx < stringCache.length) {
                stringCache[stringIdx] = value;
            }
            return value;
        }

        private int uleb(Cursor cursor) {
            int result = 0;
            int shift = 0;
            while (true) {
                int value = buf.get(cursor.pos++) & 0xFF;
                result |= (value & 0x7F) << shift;
                if ((value & 0x80) == 0) {
                    return result;
                }
                shift += 7;
            }
        }
    }
}
