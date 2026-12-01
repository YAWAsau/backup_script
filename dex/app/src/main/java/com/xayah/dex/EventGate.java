package com.xayah.dex;

import android.os.FileObserver;
import java.io.File;
import java.util.concurrent.TimeUnit;

/** Register first, snapshot/check second, await last. Notifications never authorize work. */
final class EventGate implements AutoCloseable {
    private long generation;
    private boolean closed, fallback, fileFallback;
    private FileObserver observer;
    private Thread waiter;
    private Process helper;
    EventGate(File directory) {
        if(directory==null)return;
        fileFallback=true;
        observer=new FileObserver(directory.getPath(),FileObserver.CREATE|FileObserver.DELETE|
                FileObserver.MOVED_FROM|FileObserver.MOVED_TO|FileObserver.CLOSE_WRITE|
                FileObserver.MODIFY|FileObserver.ATTRIB|FileObserver.DELETE_SELF|FileObserver.MOVE_SELF) {
            @Override public void onEvent(int event,String path) {synchronized(EventGate.this){fileFallback=(event&(FileObserver.DELETE_SELF|FileObserver.MOVE_SELF|0x2000|0x8000))!=0;}signal();}
        };
        // FileObserver does not report setup failure. Until the first actual
        // callback proves the watch is active, retain the bounded fallback.
        try {
            observer.startWatching();
            // Prove registration even when a guard's directory is otherwise idle.
            java.nio.file.Path probe=java.nio.file.Files.createTempFile(directory.toPath(),".event-probe-",".tmp",
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
            java.nio.file.Files.deleteIfExists(probe);
        }catch(Exception unavailable){fileFallback=true;}
    }
    synchronized long snapshot(){return generation;}
    synchronized void signal(){generation++;notifyAll();}
    synchronized void await(long observed,long deadline)throws InterruptedException {
        while(!closed&&generation==observed) {
            long left=deadline-System.nanoTime();if(left<=0)return;
            if(fallback||fileFallback)left=Math.min(left,TimeUnit.MILLISECONDS.toNanos(100));
            TimeUnit.NANOSECONDS.timedWait(this,left);
            if(fallback||fileFallback)return;
        }
    }
    void child(Process child) {
        waiter=new Thread(()->{try{child.waitFor();signal();}catch(InterruptedException ignored){Thread.currentThread().interrupt();}},"event-child-exit");
        waiter.setDaemon(true);waiter.start();
    }
    void owner(int pid,long timeoutMillis) {
        owner(pid,timeoutMillis,false);
    }
    private void owner(int pid,long timeoutMillis,boolean boottime) {
        try {
            String path=CgroupFreezeUtil.nativeHelperPath();if(path==null)throw new java.io.IOException("helper missing");
            java.util.ArrayList<String> command=new java.util.ArrayList<>(java.util.Arrays.asList(new File(new File(path).getParentFile(),"speednative").getPath(),"eventwait","pid-exit-event",Integer.toString(pid),Long.toString(Math.max(1,timeoutMillis))));
            if(boottime)command.add("boottime");
            helper=new ProcessBuilder(command)
                .redirectOutput(new File("/dev/null")).redirectError(new File("/dev/null")).start();
            final Process owned=helper;
            waiter=new Thread(()->{try{int rc=owned.waitFor();synchronized(this){if(rc!=0&&rc!=124)fallback=true;}signal();}catch(InterruptedException ignored){Thread.currentThread().interrupt();}},"event-owner-exit");
            waiter.setDaemon(true);waiter.start();
        } catch(Exception unavailable) {synchronized(this){fallback=true;}signal();}
    }
    static void until(File directory,int pid,long timeoutMillis,java.util.function.BooleanSupplier pending)throws InterruptedException {
        if(!pending.getAsBoolean())return; // Rechecked after registration below.
        // Timeline's original elapsedRealtime deadline includes device suspend.
        long deadline=android.os.SystemClock.elapsedRealtimeNanos()+TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        try(EventGate events=new EventGate(directory)) {
            events.owner(pid>1?pid:android.os.Process.myPid(),timeoutMillis,true);
            for(;;) {
                long observed=events.snapshot();
                long remaining=deadline-android.os.SystemClock.elapsedRealtimeNanos();
                if(!pending.getAsBoolean()||remaining<=0)return;
                events.await(observed,System.nanoTime()+remaining);
            }
        }
    }
    @Override public void close() {
        synchronized(this){closed=true;notifyAll();}
        if(observer!=null)observer.stopWatching();
        if(helper!=null&&helper.isAlive())helper.destroyForcibly();
        if(waiter!=null)waiter.interrupt();
        if(helper!=null)try{helper.waitFor(2,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
}
