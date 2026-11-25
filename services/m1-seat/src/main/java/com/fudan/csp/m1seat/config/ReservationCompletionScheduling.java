package com.fudan.csp.m1seat.config;

import com.fudan.csp.m1seat.application.ReservationCompletionWorker;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/** Uses the established lifecycle switch while remaining independent of expiry's upstream reads. */
@Component
public class ReservationCompletionScheduling implements SmartLifecycle {
    private final ReservationCompletionWorker worker;
    private final boolean enabled;
    private final long poll;
    private volatile ScheduledExecutorService executor;
    public ReservationCompletionScheduling(ReservationCompletionWorker worker,
            @Value("${m1.checkin.scheduling-enabled:true}") boolean enabled,
            @Value("${m1.checkin.poll-ms:30000}") long poll) {
        if(poll<1) throw new IllegalArgumentException("预约完成轮询间隔必须为正");
        this.worker=worker; this.enabled=enabled; this.poll=poll;
    }
    @Override public synchronized void start() {
        if(!enabled || executor!=null) return;
        executor=Executors.newSingleThreadScheduledExecutor(action->{
            var thread=new Thread(action,"m1-seat-completion"); thread.setDaemon(true); return thread;
        });
        executor.scheduleWithFixedDelay(()->{
            try {worker.runOnce();}
            catch(RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn(
                        "预约完成任务暂不可用 exception={}",e.getClass().getSimpleName());
            }
        },poll,poll,TimeUnit.MILLISECONDS);
    }
    @Override public synchronized void stop() {
        var running=executor; if(running==null) return;
        running.shutdownNow();
        try {if(!running.awaitTermination(50,TimeUnit.SECONDS)) running.shutdownNow();}
        catch(InterruptedException e) {running.shutdownNow(); Thread.currentThread().interrupt();}
        executor=null;
    }
    @Override public boolean isRunning() {return executor!=null && !executor.isShutdown();}
}
