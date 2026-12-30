package com.ensure.inference;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Platform;
import com.sun.jna.ptr.IntByReference;
import java.nio.file.Path;
import java.util.*;

public final class Demo {
    public static void main(String[] args) throws Exception {
        if (args.length < 4 || !"--models".equals(args[0]) || !"--text".equals(args[2])) {
            throw new IllegalArgumentException("--models <目录> --text <文本> [更多文本]");
        }
        if (Platform.isWindows() && !"UTF-8".equalsIgnoreCase(System.getProperty("native.encoding"))) {
            args = windowsArguments(args.length);
        }
        var json = new ObjectMapper();
        try (var engine = new Inference(new InferenceConfig(Path.of(args[1])))) {
            var results = engine.inferBatch(Arrays.asList(args).subList(3, args.length));
            System.out.write(json.writeValueAsBytes(results.size() == 1 ? results.getFirst() : results));
            System.out.println();
        }
    }

    /** Windows 非 UTF-8 启动器可能在进入 main 前把一个 Emoji 变成两个问号。 */
    private static String[] windowsArguments(int count) {
        var kernel = NativeLibrary.getInstance("kernel32");
        var line = kernel.getFunction("GetCommandLineW").invokePointer(new Object[0]);
        var argc = new IntByReference();
        var argv = NativeLibrary.getInstance("shell32").getFunction("CommandLineToArgvW")
                .invokePointer(new Object[]{line, argc});
        if (argv == null) throw new IllegalStateException("无法读取 Windows 宽字符参数");
        try {
            int start = argc.getValue() - count;
            if (start < 1) throw new IllegalArgumentException("请直接传入命令行参数");
            var args = argv.getWideStringArray((long) start * com.sun.jna.Native.POINTER_SIZE, count);
            if (!"--models".equals(args[0]) || !"--text".equals(args[2])) {
                throw new IllegalArgumentException("Windows 参数解析不一致");
            }
            return args;
        } finally {
            kernel.getFunction("LocalFree").invokePointer(new Object[]{argv});
        }
    }
}
