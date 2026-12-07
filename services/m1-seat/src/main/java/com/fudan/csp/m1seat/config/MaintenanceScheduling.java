package com.fudan.csp.m1seat.config;

import com.fudan.csp.m1seat.application.MaintenanceWorker;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/** 维修补偿复用签到后台开关和轮询间隔，独立于外部通知的可用性。 */
@Component
public class MaintenanceScheduling implements SmartLifecycle {
    private final MaintenanceWorker worker;
    private final boolean enabled;
    private final long poll;
    private volatile ScheduledExecutorService executor;
    public MaintenanceScheduling(MaintenanceWorker worker,
            @Value("${m1.checkin.scheduling-enabled:true}") boolean enabled,
            @Value("${m1.checkin.poll-ms:30000}") long poll) {
        if(poll<1) throw new IllegalArgumentException("维修后台轮询间隔必须为正");
        this.worker=worker; this.enabled=enabled; this.poll=poll;
    }
    @Override public synchronized void start() {
        if(!enabled || executor!=null) return;
        executor=Executors.newSingleThreadScheduledExecutor(r->{
            var t=new Thread(r,"m1-maintenance"); t.setDaemon(true); return t;
        });
        executor.scheduleWithFixedDelay(()->{
            try {worker.runOnce(); worker.deliver();}
            catch(RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("维修后台暂不可用 exception={}",e.getClass().getSimpleName());
            }
        },poll,poll,TimeUnit.MILLISECONDS);
    }
    @Override public synchronized void stop() {
        if(executor==null) return;
        executor.shutdownNow();
        try {executor.awaitTermination(50,TimeUnit.SECONDS);}
        catch(InterruptedException e) {Thread.currentThread().interrupt();}
        executor=null;
    }
    @Override public boolean isRunning() {return executor!=null && !executor.isShutdown();}
}
