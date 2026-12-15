package com.applauncher;

import com.applauncher.api.ApiServer;
import com.applauncher.config.AppSet;
import com.applauncher.config.LauncherSettings;
import com.applauncher.supervisor.AppManager;
import com.applauncher.util.Log;
import com.applauncher.util.Tokens;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;

/**
 * 런처 서비스 본체 — 설정을 읽고, 앱마다 supervisor 를 띄우고, 관리 API 를 연다. {@code java -jar app-launcher.jar --run} 이 이것을 돈다.
 * 테스트는 이 클래스를 직접 만들어 {@link #start()} · {@link #stop()} 한다.
 */
public final class LauncherService {

    private final Path home;
    private final PrintStream console;
    private LauncherSettings settings;
    private AppManager manager;
    private ApiServer api;
    private FileChannel lockChannel;
    private FileLock lock;
    private int port;
    private final CountDownLatch stopped = new CountDownLatch(1);
    private volatile boolean running;

    public LauncherService(Path home, PrintStream console) {
        this.home = home.toAbsolutePath().normalize();
        this.console = console;
    }

    /** 기동. 같은 home 에 런처가 이미 있으면 {@link IllegalStateException}. */
    public synchronized void start() throws IOException {
        Files.createDirectories(home);
        settings = LauncherSettings.load(home);
        Log.configure(settings.logDir(), console, settings.timeZone(), settings.logKeepDays());
        lockChannel = FileChannel.open(home.resolve("launcher.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            lock = lockChannel.tryLock();
        } catch (OverlappingFileLockException e) {
            lock = null;
        }
        if (lock == null) {
            lockChannel.close();
            throw new IllegalStateException("another launcher is already running in " + home);
        }
        Log.info(null, "app-launcher " + Main.version() + " starting in " + home);
        settings.permissionWarnings().forEach(w -> Log.warn(null, w));
        String adminToken = Tokens.readOrCreate(settings.tokenFile());
        AppSet set = AppSet.load(settings.appsDir(), home);
        Log.info(null, set.apps().size() + " app(s) registered " + set.apps().keySet()
                + (set.errors().isEmpty() ? "" : ", " + set.errors().size() + " with configuration errors " + set.errors().keySet()));
        manager = new AppManager(settings, set);
        manager.open();
        api = new ApiServer(manager, adminToken, Main.version());
        port = api.start(settings.apiBind(), settings.apiPort());
        String host = settings.apiBind().equals("0.0.0.0") || settings.apiBind().equals("::") ? "127.0.0.1" : settings.apiBind();
        manager.setApiUrl("http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port);
        if (!isLoopback(settings.apiBind())) {
            Log.warn(null, "api.bind=" + settings.apiBind() + " is not a loopback address — the API has no TLS");
        }
        Log.info(null, "management API on " + settings.apiBind() + ":" + port);
        manager.startAll(true);
        running = true;
    }

    private static boolean isLoopback(String bind) {
        return bind.equals("127.0.0.1") || bind.equals("localhost") || bind.equals("::1");
    }

    /** 종료 — {@code on-shutdown} 에 따라 앱을 두거나 멈춘다. */
    public synchronized void stop() {
        if (!running) return;
        running = false;
        Log.info(null, "stopping (" + (settings.stopAppsOnShutdown() ? "stopping apps" : "apps keep running") + ")");
        api.stop();
        manager.shutdown(settings.stopAppsOnShutdown());
        try {
            lock.release();
            lockChannel.close();
        } catch (IOException ignored) {
            // 프로세스가 끝나면 풀린다
        }
        Log.info(null, "stopped");
        stopped.countDown();
    }

    public void awaitStop() throws InterruptedException {
        stopped.await();
    }

    public int port() {
        return port;
    }

    public AppManager manager() {
        return manager;
    }
}
