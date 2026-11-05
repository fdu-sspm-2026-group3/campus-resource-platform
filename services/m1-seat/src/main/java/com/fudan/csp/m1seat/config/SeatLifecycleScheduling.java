package com.fudan.csp.m1seat.config;

import com.fudan.csp.m1seat.application.SeatExpiryWorker;
import com.fudan.csp.m1seat.infrastructure.SeatViolationNotifier;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/** Independent lifecycle avoids enabling other services' disabled test schedulers. */
@Component
public class SeatLifecycleScheduling implements SmartLifecycle {
    private final SeatExpiryWorker expiry;
    private final SeatViolationNotifier notifier;
    private final boolean enabled;
    private final long poll;
    private volatile ScheduledExecutorService executor;
    public SeatLifecycleScheduling(SeatExpiryWorker expiry,SeatViolationNotifier notifier,
            @Value("${m1.checkin.scheduling-enabled:true}") boolean enabled,@Value("${m1.checkin.poll-ms:30000}") long poll) {
        if(poll<1) throw new IllegalArgumentException("签到后台轮询间隔必须为正");
        this.expiry=expiry; this.notifier=notifier; this.enabled=enabled; this.poll=poll;
    }
    @Override public synchronized void start() {
        if(!enabled || executor!=null) return;
        executor=Executors.newSingleThreadScheduledExecutor(r->{var t=new Thread(r,"m1-seat-expiry"); t.setDaemon(true); return t;});
        executor.scheduleWithFixedDelay(()->{safe(expiry::runOnce); safe(notifier::runOnce);},poll,poll,TimeUnit.MILLISECONDS);
    }
    private void safe(Runnable action) {
        try {action.run();} catch(RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("签到后台任务暂不可用 exception={}",e.getClass().getSimpleName());
        }
    }
    @Override public void stop() {
        var running=executor; if(running==null) return;
        running.shutdownNow();
        try {if(!running.awaitTermination(50,TimeUnit.SECONDS)) running.shutdownNow();}
        catch(InterruptedException e) {running.shutdownNow(); Thread.currentThread().interrupt();}
        executor=null;
    }
    @Override public boolean isRunning() {return executor!=null && !executor.isShutdown();}
}
