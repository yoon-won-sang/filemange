package com.filemanager.handler;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.multipart.DefaultHttpDataFactory;
import io.netty.handler.codec.http.multipart.FileUpload;
import io.netty.handler.codec.http.multipart.HttpPostRequestDecoder;
import io.netty.handler.codec.http.multipart.InterfaceHttpData;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/**
 * HTTP 요청 핸들러 (채널당 1개 인스턴스, 공유하지 않음).
 *
 * 처리 흐름:
 *   HttpRequest      -> POST /upload 이면 디코더 생성
 *   HttpContent x N  -> 디코더에 조각을 넘김 (작으면 메모리, 크면 임시파일에 기록)
 *   LastHttpContent  -> 디코더 완료. 파일 이동은 가상 스레드 풀로 넘기고(비동기),
 *                       완료 후 이벤트 루프에서 응답을 쓴다.
 *
 * 핵심: EventLoop 스레드에서 파일 쓰기/이동 같은 blocking 작업을 하지 않는다.
 */
public final class FileUploadRequestHandler extends SimpleChannelInboundHandler<HttpObject> {

    /** 파일 1개당 최대 크기 (100MB). 초과하면 디코더가 예외를 던진다. */
    private static final long MAX_FILE_SIZE = 100L * 1024 * 1024;

    private static final String UPLOAD_FORM = """
            <!DOCTYPE html>
            <html><body>
            <h1>FileManager</h1>
            <form action="/upload" method="post" enctype="multipart/form-data">
              <input type="file" name="file" multiple>
              <button type="submit">Upload</button>
            </form>
            </body></html>
            """;

    private final Path uploadDir;
    private final Path tempDir;
    private final ExecutorService fileIoExecutor;

    // 요청 진행 중일 때만 사용하는 상태. LastHttpContent 이후에는 지역 변수로 캡처해 넘긴다.
    private HttpPostRequestDecoder decoder;
    private DefaultHttpDataFactory dataFactory;

    public FileUploadRequestHandler(Path uploadDir, ExecutorService fileIoExecutor) {
        this.uploadDir = uploadDir;
        this.tempDir = uploadDir.resolve(".tmp-incoming");
        this.fileIoExecutor = fileIoExecutor;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, HttpObject msg) {
        if (msg instanceof HttpRequest request) {
            handleRequest(ctx, request);
        } else if (msg instanceof HttpContent content) {
            handleContent(ctx, content);
        }
        // 그 외 메시지(예: HttpTrailer)는 무시. SimpleChannelInboundHandler가 자동 release 한다.
    }

    private void handleRequest(ChannelHandlerContext ctx, HttpRequest request) {
        String path = new QueryStringDecoder(request.uri()).path();

        if (HttpMethod.GET.equals(request.method()) && "/".equals(path)) {
            sendResponse(ctx, HttpResponseStatus.OK, "text/html; charset=UTF-8", UPLOAD_FORM);
            return;
        }
        if (HttpMethod.GET.equals(request.method()) && "/health".equals(path)) {
            sendResponse(ctx, HttpResponseStatus.OK, "text/plain; charset=UTF-8", "OK");
            return;
        }
        if (!HttpMethod.POST.equals(request.method()) || !"/upload".equals(path)) {
            sendResponse(ctx, HttpResponseStatus.NOT_FOUND, "text/plain; charset=UTF-8", "Not Found");
            return;
        }
        if (!HttpPostRequestDecoder.isMultipart(request)) {
            sendResponse(ctx, HttpResponseStatus.BAD_REQUEST, "text/plain; charset=UTF-8",
                    "multipart/form-data 요청이 필요합니다.");
            return;
        }

        try {
            Files.createDirectories(tempDir);
            // MINSIZE(16KB) 기준: 작은 파일은 메모리, 큰 파일은 tempDir의 임시파일로 기록된다.
            DefaultHttpDataFactory factory = new DefaultHttpDataFactory(DefaultHttpDataFactory.MINSIZE);
            factory.setMaxLimit(MAX_FILE_SIZE);
            factory.setBaseDir(tempDir.toString());

            this.dataFactory = factory;
            this.decoder = new HttpPostRequestDecoder(factory, request);
        } catch (Exception e) {
            cleanupDecoder();
            sendResponse(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    "text/plain; charset=UTF-8", "업로드 준비 실패: " + e.getMessage());
        }
    }

    private void handleContent(ChannelHandlerContext ctx, HttpContent content) {
        if (decoder == null) {
            return; // 업로드 요청이 아닌 본문은 무시 (자동 release됨)
        }
        try {
            // offer()가 content를 복사하므로, 이후 핸들러의 자동 release와 충돌하지 않는다.
            decoder.offer(content);
        } catch (Exception e) {
            cleanupDecoder();
            sendResponse(ctx, HttpResponseStatus.BAD_REQUEST, "text/plain; charset=UTF-8",
                    "업로드 파싱 실패: " + e.getMessage());
            return;
        }
        if (content instanceof LastHttpContent) {
            finishUpload(ctx);
        }
    }

    /** LastHttpContent: 파일 저장을 비동기로 위임하고, 완료 시점에 응답한다. */
    private void finishUpload(ChannelHandlerContext ctx) {
        // 필드를 비우고 지역 변수로 캡처: 응답 전 다음 요청이 도착해도 상태가 섞이지 않는다.
        HttpPostRequestDecoder capturedDecoder = this.decoder;
        this.decoder = null;
        this.dataFactory = null;

        List<FileUpload> uploads = new ArrayList<>();
        try {
            for (InterfaceHttpData data : capturedDecoder.getBodyHttpDatas()) {
                if (data instanceof FileUpload fileUpload) {
                    uploads.add(fileUpload);
                }
            }
        } catch (Exception e) {
            destroyQuietly(capturedDecoder);
            sendResponse(ctx, HttpResponseStatus.BAD_REQUEST, "text/plain; charset=UTF-8",
                    "업로드 데이터 확인 실패: " + e.getMessage());
            return;
        }

        if (uploads.isEmpty()) {
            destroyQuietly(capturedDecoder);
            sendResponse(ctx, HttpResponseStatus.BAD_REQUEST, "text/plain; charset=UTF-8",
                    "file 파트가 없습니다. (form field name='file')");
            return;
        }

        try {
            fileIoExecutor.execute(() -> {
                List<String> saved = new ArrayList<>();
                Exception error = null;
                try {
                    for (FileUpload upload : uploads) {
                        Path dest = resolveUniqueDestination(upload.getFilename());
                        // 메모리/디스크 어느 쪽이든 renameTo가 알아서 파일로 만들어 준다.
                        upload.renameTo(dest.toFile());
                        saved.add(dest.getFileName() + " (" + upload.length() + " bytes)");
                    }
                } catch (Exception e) {
                    error = e;
                } finally {
                    // renameTo 성공 시 실제 파일은 이미 이동됐으므로 destroy()가 지우지 않는다.
                    // 실패한 임시파일/메모리 버퍼는 여기서 정리된다.
                    destroyQuietly(capturedDecoder);
                }

                // 응답 쓰기는 반드시 이벤트 루프 스레드에서 (Netty 스레드 규칙)
                String body = (error == null)
                        ? "Upload OK: " + String.join(", ", saved)
                        : "저장 실패: " + error.getMessage();
                HttpResponseStatus status = (error == null)
                        ? HttpResponseStatus.OK
                        : HttpResponseStatus.INTERNAL_SERVER_ERROR;
                if (ctx.channel().isActive()) {
                    ctx.executor().execute(() -> sendResponse(ctx, status, "text/plain; charset=UTF-8", body));
                }
            });
        } catch (RejectedExecutionException e) {
            destroyQuietly(capturedDecoder);
            sendResponse(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR,
                    "text/plain; charset=UTF-8", "서버가 종료 중입니다.");
        }
    }

    /**
     * 경로 조작(Path Traversal) 방어 + 중복 파일명 회피.
     * 예: "../../etc/passwd" -> uploadDir/passwd, 이미 있으면 "passwd (1)".
     */
    private Path resolveUniqueDestination(String filename) throws IOException {
        if (filename == null || filename.isBlank()) {
            throw new IOException("파일명이 없습니다.");
        }
        String normalized = filename.replace('\\', '/');
        Path fileNameOnly = Path.of(normalized).getFileName();
        if (fileNameOnly == null || fileNameOnly.toString().isBlank()
                || ".".equals(fileNameOnly.toString()) || "..".equals(fileNameOnly.toString())) {
            throw new IOException("잘못된 파일명: " + filename);
        }

        String safeName = fileNameOnly.toString();
        Path dest = uploadDir.resolve(safeName).normalize();
        if (!dest.startsWith(uploadDir)) {
            throw new IOException("잘못된 파일명: " + filename);
        }

        if (!Files.exists(dest)) {
            return dest;
        }
        String stem = safeName;
        String ext = "";
        int dot = safeName.lastIndexOf('.');
        if (dot > 0) {
            stem = safeName.substring(0, dot);
            ext = safeName.substring(dot);
        }
        for (int i = 1; ; i++) {
            Path candidate = uploadDir.resolve(stem + " (" + i + ")" + ext).normalize();
            if (!Files.exists(candidate)) {
                return candidate;
            }
        }
    }

    private void cleanupDecoder() {
        destroyQuietly(this.decoder);
        this.decoder = null;
        this.dataFactory = null;
    }

    private static void destroyQuietly(HttpPostRequestDecoder decoder) {
        if (decoder == null) {
            return;
        }
        try {
            decoder.destroy();
        } catch (Exception ignored) {
            // 정리 중 예외는 무시한다 (이미 끊긴 연결 등)
        }
    }

    private static void sendResponse(ChannelHandlerContext ctx, HttpResponseStatus status,
                                     String contentType, String body) {
        if (!ctx.channel().isActive()) {
            return;
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response =
                new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(bytes));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
        HttpUtil.setContentLength(response, bytes.length);
        response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        // 클라이언트가 업로드 도중 연결을 끊으면 임시파일/버퍼를 정리한다.
        cleanupDecoder();
        ctx.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        System.err.println("[FileManager] handler error: " + cause.getMessage());
        cleanupDecoder();
        ctx.close();
    }
}
