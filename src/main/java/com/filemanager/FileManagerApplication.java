package com.filemanager;

import com.filemanager.server.FileUploadServer;

import java.nio.file.Path;

/**
 * 진입점. 사용법:
 *   java -jar ... --port=8080 --upload-dir=/path/to/uploads
 *   (gradle run --args="--port=8080 --upload-dir=uploads" 로도 실행 가능)
 */
public final class FileManagerApplication {

    public static void main(String[] args) throws InterruptedException {
        int port = 8080;
        Path uploadDir = Path.of("uploads");

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--help".equals(arg) || "-h".equals(arg)) {
                System.out.println("Usage: --port=<port> --upload-dir=<dir>");
                return;
            } else if (arg.startsWith("--port=")) {
                port = parsePort(arg.substring("--port=".length()));
            } else if ("--port".equals(arg) && i + 1 < args.length) {
                port = parsePort(args[++i]);
            } else if (arg.startsWith("--upload-dir=")) {
                uploadDir = Path.of(arg.substring("--upload-dir=".length()));
            } else if ("--upload-dir".equals(arg) && i + 1 < args.length) {
                uploadDir = Path.of(args[++i]);
            } else {
                System.err.println("Unknown argument: " + arg + " (try --help)");
                System.exit(1);
            }
        }

        FileUploadServer server = new FileUploadServer(port, uploadDir);
        // Ctrl+C 시에도 EventLoopGroup을 정리하기 위한 shutdown hook
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "shutdown-hook"));

        server.start(); // 종료 전까지 블로킹
    }

    private static int parsePort(String value) {
        int port;
        try {
            port = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            System.err.println("Invalid port: " + value);
            System.exit(1);
            return -1; // 도달 불가
        }
        if (port < 1 || port > 65535) {
            System.err.println("Port out of range (1-65535): " + port);
            System.exit(1);
        }
        return port;
    }
}
