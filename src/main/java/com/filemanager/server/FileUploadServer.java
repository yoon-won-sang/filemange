package com.filemanager.server;

import com.filemanager.handler.FileUploadRequestHandler;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpServerCodec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Netty NIO 서버 부트스트랩.
 *
 * 스레드 모델:
 * - boss   : accept 전용 (1개 스레드)
 * - worker : 연결된 채널의 입출력 전용 (CPU 코어 수만큼)
 * - fileIoExecutor : 파일 이동 같은 blocking I/O 전용 (아래 참조)
 *
 * EventLoop 스레드에서는 절대 파일 쓰기/이동 같은 blocking 작업을 하지 않는다.
 * 하나의 연결이 느려져도 다른 연결을 막지 않기 위해서다.
 */
public final class FileUploadServer {

    private final int port;
    private final Path uploadDir;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    // Java 21+ 가상 스레드: blocking 파일 I/O를 이벤트 루프 밖으로 빼는 용도.
    // 플랫폼 스레드 풀과 달리 태스크마다 스레드를 새로 만들지만 가볍고 저렴하다.
    private ExecutorService fileIoExecutor;
    private Channel serverChannel;

    public FileUploadServer(int port, Path uploadDir) {
        this.port = port;
        this.uploadDir = uploadDir.toAbsolutePath().normalize();
    }

    /** 서버를 바인딩하고 종료될 때까지 블로킹한다. */
    public void start() throws InterruptedException {
        try {
            Files.createDirectories(uploadDir);
        } catch (IOException e) {
            throw new IllegalStateException("업로드 디렉터리를 만들 수 없습니다: " + uploadDir, e);
        }

        // Netty 4.2부터 NioEventLoopGroup은 deprecated -> MultiThreadIoEventLoopGroup + NioIoHandler 팩토리 사용
        bossGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        workerGroup = new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory()); // 기본값: CPU 코어 * 2
        fileIoExecutor = Executors.newVirtualThreadPerTaskExecutor();

        ServerBootstrap bootstrap = new ServerBootstrap();
        bootstrap.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .option(ChannelOption.SO_BACKLOG, 1024)
                // TCP_NODELAY: 작은 응답도 Nagle 알고리즘에 묶이지 않고 즉시 전송
                .childOption(ChannelOption.TCP_NODELAY, true)
                // 쓰기 버퍼가 너무 커지면 채널을 자동으로 읽기 중단(write buffer watermark)
                .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(32 * 1024, 64 * 1024))
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast("http-codec", new HttpServerCodec());
                        // 핸들러는 채널마다 1개씩 생성한다 (상태를 필드에 가지므로 공유 금지)
                        ch.pipeline().addLast("file-upload-handler",
                                new FileUploadRequestHandler(uploadDir, fileIoExecutor));
                    }
                });

        ChannelFuture future = bootstrap.bind(port).sync();
        serverChannel = future.channel();
        System.out.println("[FileManager] listening on port " + port + ", uploadDir=" + uploadDir);

        // 서버 채널이 닫힐 때까지 대기 (stop()이 닫으면 여기서 리턴)
        serverChannel.closeFuture().sync();
    }

    public void stop() {
        if (serverChannel != null) {
            serverChannel.close().awaitUninterruptibly();
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully().awaitUninterruptibly();
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully().awaitUninterruptibly();
        }
        if (fileIoExecutor != null) {
            fileIoExecutor.close();
        }
        System.out.println("[FileManager] stopped");
    }
}
