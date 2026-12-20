package com.example.aiacademy;

import com.example.aiacademy.model.ContactMessage;
import com.example.aiacademy.repo.ContactMessageRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/contact")
public class ContactController {

  private static final Pattern EMAIL =
      Pattern.compile("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}$");

  @Autowired
  private ContactMessageRepository repo;

  @Autowired
  private JavaMailSender mailSender;

  @Autowired
  private ObjectMapper mapper;

  @Value("${spring.mail.username}")
  private String mailFrom;

  @Value("${contact.mail.to}")
  private String mailTo;

  @Value("${contact.whatsapp.phone:}")
  private String waPhone;

  @Value("${contact.whatsapp.apikey:}")
  private String waApiKey;

  private final HttpClient http = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(8)).build();
  private final Map<String, Long> lastSent = new ConcurrentHashMap<>();

  // ---- existing: admin panel reads all messages ----
  @GetMapping("/all")
  public ResponseEntity<?> getAllMessages() {
    return ResponseEntity.ok(repo.findAll());
  }

  // ---- contact form: saves to DB + email to you + WhatsApp to you ----
  // works on both  POST /api/contact  and  POST /api/contact/send
  @PostMapping({"", "/send"})
  public ResponseEntity<?> send(@RequestBody Map<String, String> body) {

    // hidden trap field: real visitors leave it empty, bots fill it
    if (!clean(body.get("website")).isEmpty()) {
      return ok();
    }

    String name = oneLine(body.get("name"), 100);
    String email = oneLine(body.get("email"), 150);
    String phone = oneLine(body.get("phone"), 20);
    String type = oneLine(body.get("type"), 100);
    String message = clean(body.get("message"));
    if (message.length() > 5000) message = message.substring(0, 5000);

    if (name.length() < 2 || !EMAIL.matcher(email).matches()
        || type.isEmpty() || message.length() < 5) {
      return error(HttpStatus.BAD_REQUEST,
          "Please fill in your name, a valid email and your message.");
    }

    long now = System.currentTimeMillis();
    Long prev = lastSent.put(email.toLowerCase(), now);
    if (prev != null && now - prev < 30_000) {
      return error(HttpStatus.TOO_MANY_REQUESTS,
          "Please wait a few seconds before sending another message.");
    }

    // 1) save in database (so it still shows in your admin panel)
    boolean saved = false;
    try {
      Map<String, Object> row = new HashMap<>();
      row.put("name", name);
      row.put("email", email);
      row.put("phone", phone);
      row.put("subject", type);
      row.put("type", type);
      row.put("message", "[Enquiry: " + type + "]\n" + message);
      ContactMessage entity = mapper.convertValue(row, ContactMessage.class);
      repo.save(entity);
      saved = true;
    } catch (Exception e) {
      System.err.println("Contact DB save failed: " + e.getMessage());
    }

    // 2) email to you
    boolean mailed = false;
    try {
      SimpleMailMessage mail = new SimpleMailMessage();
      mail.setFrom(mailFrom);
      mail.setTo(mailTo);
      mail.setReplyTo(email);
      mail.setSubject("New enquiry: " + type + " - " + name);
      mail.setText("New enquiry from the website\n\n"
          + "Name: " + name + "\n"
          + "Email: " + email + "\n"
          + "Phone: " + (phone.isEmpty() ? "Not provided" : phone) + "\n"
          + "Enquiry type: " + type + "\n\n"
          + "Message:\n" + message + "\n");
      mailSender.send(mail);
      mailed = true;
    } catch (Exception e) {
      System.err.println("Contact email failed: " + e.getMessage());
    }

    if (!saved && !mailed) {
      return error(HttpStatus.INTERNAL_SERVER_ERROR,
          "We could not send your enquiry right now.");
    }

    // 3) WhatsApp to your number (runs in background, never blocks the form)
    String wa = "*New website enquiry*\n"
        + "Name: " + name + "\n"
        + "Email: " + email + "\n"
        + "Phone: " + (phone.isEmpty() ? "Not provided" : phone) + "\n"
        + "Type: " + type + "\n"
        + "Message: " + (message.length() > 500 ? message.substring(0, 500) + "..." : message);
    CompletableFuture.runAsync(() -> sendWhatsApp(wa));

    return ok();
  }

  private void sendWhatsApp(String text) {
    if (waPhone.isBlank() || waApiKey.isBlank()) return;
    try {
      String url = "https://api.callmebot.com/whatsapp.php"
          + "?phone=" + URLEncoder.encode(waPhone, StandardCharsets.UTF_8)
          + "&text=" + URLEncoder.encode(text, StandardCharsets.UTF_8)
          + "&apikey=" + URLEncoder.encode(waApiKey, StandardCharsets.UTF_8);
      HttpRequest req = HttpRequest.newBuilder(URI.create(url))
          .timeout(Duration.ofSeconds(15)).GET().build();
      HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
      if (res.statusCode() != 200) {
        System.err.println("WhatsApp notify failed: " + res.statusCode() + " " + res.body());
      }
    } catch (Exception e) {
      System.err.println("WhatsApp notify error: " + e.getMessage());
    }
  }

  // ---------- helpers ----------
  private static String clean(String s) {
    return s == null ? "" : s.replace("\u0000", "").trim();
  }

  private static String oneLine(String s, int max) {
    String v = clean(s).replaceAll("[\\r\\n]+", " ");
    return v.length() > max ? v.substring(0, max) : v;
  }

  private static ResponseEntity<?> ok() {
    return ResponseEntity.ok(java.util.Map.of("message", "received"));
  }

  private static ResponseEntity<?> error(HttpStatus status, String msg) {
    return ResponseEntity.status(status).body(java.util.Map.of("message", msg));
  }
}