package com.fudan.csp.m1seat.config;

import com.fudan.csp.m1seat.application.ReservationReminderDispatcher;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

@Component
public class ReservationReminderScheduling implements SmartLifecycle {
    private final ReservationReminderDispatcher dispatcher;
    private final boolean enabled;
    private final long poll;
    private volatile ScheduledExecutorService executor;
    public ReservationReminderScheduling(ReservationReminderDispatcher dispatcher,
            @Value("${m1.reminder.scheduling-enabled:true}") boolean enabled,@Value("${m1.reminder.poll-ms:30000}") long poll) {
        if(poll<1) throw new IllegalArgumentException("提醒轮询间隔必须为正");
        this.dispatcher=dispatcher; this.enabled=enabled; this.poll=poll;
    }
    @Override public synchronized void start() {
        if(!enabled || executor!=null) return;
        executor=Executors.newSingleThreadScheduledExecutor(r->{var t=new Thread(r,"m1-seat-reminders"); t.setDaemon(true); return t;});
        executor.scheduleWithFixedDelay(()->{
            try {dispatcher.runOnce();} catch(RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("提醒后台任务暂不可用 exception={}",e.getClass().getSimpleName());
            }
        },poll,poll,TimeUnit.MILLISECONDS);
    }
    @Override public void stop() {
        var running=executor; if(running==null) return; running.shutdownNow();
        try {if(!running.awaitTermination(50,TimeUnit.SECONDS)) running.shutdownNow();}
        catch(InterruptedException e) {running.shutdownNow(); Thread.currentThread().interrupt();}
        executor=null;
    }
    @Override public boolean isRunning() {return executor!=null && !executor.isShutdown();}
}
