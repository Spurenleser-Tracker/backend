package pl.pasha.spurenleser.backend;

import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

@Component
final class InvitationMail {
    private final JavaMailSenderImpl sender = new JavaMailSenderImpl();
    private final String from;
    private final String origin;

    InvitationMail(@Value("${tracker.smtp.host}") String host, @Value("${tracker.smtp.port}") int port,
            @Value("${tracker.smtp.username}") String username, @Value("${tracker.smtp.password}") String password,
            @Value("${tracker.smtp.from}") String from, @Value("${tracker.smtp.origin}") String origin) {
        this.from = from;
        this.origin = origin;
        sender.setHost(host);
        sender.setPort(port);
        sender.setUsername(username);
        sender.setPassword(password);
        var properties = sender.getJavaMailProperties();
        properties.setProperty("mail.smtp.auth", "true");
        properties.setProperty("mail.smtp.starttls.enable", "true");
        properties.setProperty("mail.smtp.starttls.required", "true");
        properties.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        properties.setProperty("mail.smtp.connectiontimeout", "4000");
        properties.setProperty("mail.smtp.timeout", "6000");
        properties.setProperty("mail.smtp.writetimeout", "5000");
    }

    boolean available() {
        return !from.isBlank() && !sender.getHost().isBlank() && !sender.getPassword().isBlank()
                && !sender.getUsername().isBlank() && origin.startsWith("https://");
    }

    void send(String recipient, String token, String language) {
        String text = switch (language) {
            case "ru" -> "Вам открывают просмотр трекера в Spurenleser. Войдите или зарегистрируйтесь с этим адресом почты и примите приглашение. Ссылка действует 7 дней. Если вы не ждали приглашения, проигнорируйте письмо.";
            case "uk" -> "Вас запрошують переглядати трекер у Spurenleser. Увійдіть або зареєструйтеся з цією адресою та прийміть запрошення. Посилання діє 7 днів. Якщо ви не очікували запрошення, проігноруйте лист.";
            case "de" -> "Du wurdest eingeladen, einen Tracker in Spurenleser anzusehen. Melde dich mit dieser E-Mail-Adresse an oder registriere dich damit. Nimm die Einladung innerhalb von 7 Tagen an. Falls du keine Einladung erwartet hast, kannst du diese E-Mail ignorieren.";
            default -> "You are invited to view a tracker in Spurenleser. Sign in or register with this email address and accept the invitation within 7 days. If you did not expect this invitation, ignore this email.";
        };
        sender.send(message -> {
            var helper = new MimeMessageHelper(message, StandardCharsets.UTF_8.name());
            helper.setFrom(from, "Spurenleser");
            helper.setTo(recipient);
            helper.setSubject(switch (language) {
                case "ru" -> "Приглашение в Spurenleser";
                case "uk" -> "Запрошення до Spurenleser";
                case "de" -> "Einladung zu Spurenleser";
                default -> "Spurenleser invitation";
            });
            helper.setText(text + "\n\n" + origin + "/#invite=" + token + "\n");
            message.setHeader("X-MSYS-API", "{\"options\":{\"transactional\":true,\"open_tracking\":false,\"click_tracking\":false}}");
        });
    }
}
