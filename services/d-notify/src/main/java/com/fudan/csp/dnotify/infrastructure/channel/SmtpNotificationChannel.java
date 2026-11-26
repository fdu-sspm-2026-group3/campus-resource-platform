package com.fudan.csp.dnotify.infrastructure.channel;

import com.fudan.csp.dnotify.domain.Channel;
import com.fudan.csp.dnotify.domain.NotificationChannel;
import jakarta.mail.internet.InternetAddress;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

@Component
public class SmtpNotificationChannel implements NotificationChannel {
    private final JavaMailSenderImpl sender = new JavaMailSenderImpl();
    private final String from;
    private final boolean configured;
    public SmtpNotificationChannel(@Value("${notify.smtp.host:}") String host,
            @Value("${notify.smtp.port:587}") int port, @Value("${notify.smtp.from:}") String from,
            @Value("${notify.smtp.username:}") String user, @Value("${notify.smtp.password:}") String password,
            @Value("${notify.smtp.starttls:true}") boolean starttls) {
        this.from = from;
        configured = !host.isBlank() && port > 0 && port <= 65535 && valid(from)
                && (user.isBlank() == password.isBlank());
        sender.setHost(host); sender.setPort(port);
        sender.setUsername(user); sender.setPassword(password);
        var properties = sender.getJavaMailProperties();
        properties.setProperty("mail.smtp.auth", Boolean.toString(!user.isBlank()));
        properties.setProperty("mail.smtp.starttls.enable", Boolean.toString(starttls));
        properties.setProperty("mail.smtp.starttls.required", Boolean.toString(starttls));
        properties.setProperty("mail.smtp.connectiontimeout", "1000");
        properties.setProperty("mail.smtp.timeout", "3000");
        properties.setProperty("mail.smtp.writetimeout", "3000");
    }
    @Override public Channel channel() { return Channel.EMAIL; }
    @Override public boolean available() { return configured; }
    @Override public DeliveryResult send(DeliveryTarget target) {
        if (!configured) return DeliveryResult.failure("SMTP未完整配置");
        if (target.addresses().isEmpty() || target.addresses().stream().anyMatch(a -> !valid(a)))
            return DeliveryResult.failure("EMAIL地址无效");
        try {
            var message = sender.createMimeMessage();
            var helper = new MimeMessageHelper(message, false, "UTF-8");
            helper.setFrom(from);
            // BCC prevents disclosure of the other recipients in the same batch.
            helper.setBcc(target.addresses().toArray(String[]::new));
            helper.setSubject(target.subject()); helper.setText(target.body(), false);
            sender.send(message);
            return DeliveryResult.ok();
        } catch (Exception e) {
            // SMTP response and exception text can include addresses and credentials.
            return DeliveryResult.failure("SMTP投递失败");
        }
    }
    private static boolean valid(String value) {
        if (value == null || value.isBlank() || value.contains("\r") || value.contains("\n")) return false;
        try { new InternetAddress(value, true).validate(); return value.contains("@"); }
        catch (Exception e) { return false; }
    }
}
