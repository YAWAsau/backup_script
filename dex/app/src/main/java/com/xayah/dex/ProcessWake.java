package com.xayah.dex;

import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.*;
import java.util.concurrent.Semaphore;

/** Pipe readability and process exit wake an interruptible Java wait. */
final class ProcessWake implements AutoCloseable {
    private final EventGate gate=new EventGate(null);
    private final Semaphore armed=new Semaphore(0);
    private FileDescriptor[] cancel;
    private Thread reader;
    private volatile boolean closed;
    private volatile boolean failed;
    private boolean cancelClosed;
    ProcessWake(Process process,InputStream input) {
        gate.child(process);
        try {
            InputStream current=input;
            while(current instanceof FilterInputStream) {
                java.lang.reflect.Field field=FilterInputStream.class.getDeclaredField("in");
                field.setAccessible(true);current=(InputStream)field.get(current);
            }
            if(!(current instanceof FileInputStream))throw new IOException("pipe descriptor unavailable");
            FileDescriptor fd=((FileInputStream)current).getFD();
            cancel=Os.pipe();
            reader=new Thread(()->{
                try {
                    StructPollfd data=new StructPollfd();data.fd=fd;data.events=(short)OsConstants.POLLIN;
                    StructPollfd stop=new StructPollfd();stop.fd=cancel[0];stop.events=(short)OsConstants.POLLIN;
                    while(!closed) {
                        armed.acquire();if(closed)return;
                        Os.poll(new StructPollfd[]{data,stop},-1);
                        if(closed||stop.revents!=0)return;
                        if((data.revents&(OsConstants.POLLERR|OsConstants.POLLNVAL))!=0)failed=true;
                        gate.signal();
                        // HUP alone cannot help again: owner-exit still wakes the caller.
                        if((data.revents&OsConstants.POLLIN)==0)return;
                    }
                }catch(Exception e){if(!closed){failed=true;gate.signal();}}finally{closeCancel();}
            },"shell-output-event");
            reader.setDaemon(true);reader.start();
        }catch(Exception unavailable){failed=true;}
    }
    long snapshot(){return gate.snapshot();}
    void await(long observed,long deadline)throws InterruptedException {
        if(failed){Thread.sleep(20);return;} // Unsupported Android pipe representation only.
        armed.release();gate.await(observed,deadline);
    }
    private synchronized void closeCancel() {
        if(cancel==null||cancelClosed)return;cancelClosed=true;
        for(FileDescriptor fd:cancel)try{Os.close(fd);}catch(Exception ignored){}
    }
    public void close() {
        closed=true;armed.release();
        synchronized(this){if(cancel!=null&&!cancelClosed)try{Os.write(cancel[1],new byte[]{1},0,1);}catch(Exception ignored){}}
        boolean interrupted=Thread.interrupted();
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        if(reader!=null)while(reader.isAlive()) {
            long left=deadline-System.nanoTime();if(left<=0)break;
            try{java.util.concurrent.TimeUnit.NANOSECONDS.timedJoin(reader,left);}
            catch(InterruptedException e){interrupted=true;}
        }
        gate.close();
        // Do not close/reuse a descriptor while a native poll still references it.
        if(reader==null||!reader.isAlive())closeCancel();
        if(interrupted)Thread.currentThread().interrupt();
    }
}
