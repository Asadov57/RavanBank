package com.financeapp.service;

import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class EmailService {

    private static final Logger log = LoggerFactory.getLogger(EmailService.class);

    public static final String GMAIL_NOT_FOUND_MESSAGE =
            "Belə bir Gmail tapılmadı (mövcud deyil)! Zəhmət olmasa mövcud olan düzgün Gmail ünvanı daxil edin.";

    public enum GmailVerifyResult {
        EXISTS,
        NOT_FOUND,
        UNREACHABLE
    }

    private static final ConcurrentHashMap<String, OtpEntry> otpStore = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Map<String, String>> pendingOutbox = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<String>> pendingDeliveryFutures = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> recentlyDelivered = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, CachedMxResult> verifiedGmailCache = new ConcurrentHashMap<>();

    private static final java.net.http.HttpClient SHARED_HTTP_CLIENT = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(8))
            .build();

    private static class CachedMxResult {
        final boolean exists;
        final long cachedAtMs;
        CachedMxResult(boolean exists) {
            this.exists = exists;
            this.cachedAtMs = System.currentTimeMillis();
        }
        boolean isExpired() {
            return (System.currentTimeMillis() - cachedAtMs) > 600_000L;
        }
    }

    private static final int RESEND_COOLDOWN_SECONDS = 30;

    private final JavaMailSender defaultMailSender;
    private final com.financeapp.repository.OtpVerificationRepository otpVerificationRepository;

    @Value("${spring.mail.username:}")
    private String gmailUsername;

    @Value("${spring.mail.password:}")
    private String gmailPassword;

    public EmailService(@Autowired(required = false) JavaMailSender defaultMailSender,
                        @Autowired(required = false) com.financeapp.repository.OtpVerificationRepository otpVerificationRepository) {
        this.defaultMailSender = defaultMailSender;
        this.otpVerificationRepository = otpVerificationRepository;
    }

    public static class OtpEntry {
        private final String code;
        private final String email;
        private final Instant createdAt;
        private int attempts;

        public OtpEntry(String code, String email) {
            this.code = code;
            this.email = email;
            this.createdAt = Instant.now();
            this.attempts = 0;
        }

        public String getCode() { return code; }
        public String getEmail() { return email; }
        public Instant getCreatedAt() { return createdAt; }
        public int getAttempts() { return attempts; }
        public void incrementAttempts() { this.attempts++; }
    }

    private String generateThreeDigitOtp() {
        return String.valueOf(ThreadLocalRandom.current().nextInt(100, 1000));
    }

    private String resolveEffectiveSender() {
        return gmailUsername != null ? gmailUsername.replaceAll("\\s+", "") : "";
    }

    private String resolveEffectivePassword() {
        return gmailPassword != null ? gmailPassword.replaceAll("\\s+", "") : "";
    }

    @org.springframework.transaction.annotation.Transactional
    public String generateAndStoreOtp(String username, String email) {
        String code = generateThreeDigitOtp();
        String cleanUser = (username != null && !username.trim().isEmpty()) ? username.trim() : null;
        String cleanEmail = (email != null && !email.trim().isEmpty()) ? email.trim() : "";

        if (cleanUser != null) {
            otpStore.remove(cleanUser.toLowerCase());
            otpStore.put(cleanUser.toLowerCase(), new OtpEntry(code, cleanEmail));
        }
        if (!cleanEmail.isEmpty()) {
            otpStore.remove(cleanEmail.toLowerCase());
            otpStore.put(cleanEmail.toLowerCase(), new OtpEntry(code, cleanEmail));
        }

        if (otpVerificationRepository != null) {
            try {
                if (!cleanEmail.isEmpty()) {
                    otpVerificationRepository.deleteAllByEmail(cleanEmail);
                }
                if (cleanUser != null) {
                    otpVerificationRepository.deleteAllByUsername(cleanUser);
                }
                otpVerificationRepository.flush();

                com.financeapp.model.OtpVerification otp = new com.financeapp.model.OtpVerification(
                        cleanEmail.isEmpty() ? (cleanUser != null ? cleanUser : "N/A") : cleanEmail,
                        cleanUser,
                        code,
                        java.time.LocalDateTime.now().plusMinutes(5)
                );
                otpVerificationRepository.saveAndFlush(otp);
            } catch (Exception e) {
                log.warn("[AsadovBank OTP DB] Köhnə OTP silinməsi/yazılması xəbərdarlığı: {}", e.getMessage());
            }
        }

        System.out.println("OTP KODU: " + code);
        log.info("[AsadovBank OTP] 3 rəqəmli kod yaradıldı (köhnə kodlar təmizləndi): username={}, email={}, OTP KODU={}", username, email, code);
        return code;
    }

    @org.springframework.transaction.annotation.Transactional
    public boolean verifyOtp(String identifier, String enteredCode) {
        if (identifier == null || enteredCode == null) {
            return false;
        }
        String key = identifier.trim().toLowerCase();
        String trimmedCode = enteredCode.trim();
        OtpEntry entry = otpStore.get(key);
        if (entry != null) {
            entry.incrementAttempts();
            if (entry.getAttempts() > 10) {
                otpStore.remove(key);
                throw new RuntimeException("Çox sayda uğursuz cəhd. Zəhmət olmasa yenidən qeydiyyatdan keçin.");
            }
            if (entry.getCode().equals(trimmedCode)) {
                otpStore.remove(key);
                if (otpVerificationRepository != null) {
                    try {
                        otpVerificationRepository.deleteAllByUsername(key);
                        otpVerificationRepository.deleteAllByEmail(key);
                    } catch (Exception ignored) {}
                }
                return true;
            }
        }

        if (otpVerificationRepository != null) {
            try {
                java.util.Optional<com.financeapp.model.OtpVerification> dbOtp =
                        otpVerificationRepository.findFirstByUsernameIgnoreCaseOrderByCreatedAtDesc(key)
                                .or(() -> otpVerificationRepository.findFirstByEmailIgnoreCaseOrderByCreatedAtDesc(key));
                if (dbOtp.isPresent()) {
                    com.financeapp.model.OtpVerification ov = dbOtp.get();
                    if (ov.getCode() != null && ov.getCode().trim().equals(trimmedCode)
                            && (ov.getExpiresAt() == null || ov.getExpiresAt().isAfter(java.time.LocalDateTime.now()))) {
                        otpVerificationRepository.deleteAllByEmail(ov.getEmail());
                        if (ov.getUsername() != null) {
                            otpVerificationRepository.deleteAllByUsername(ov.getUsername());
                        }
                        return true;
                    }
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    public int getResendCooldownRemaining(String identifier) {
        if (identifier == null) return 0;
        String key = identifier.trim().toLowerCase();
        OtpEntry entry = otpStore.get(key);
        if (entry == null) {
            return 0;
        }
        long elapsed = Instant.now().getEpochSecond() - entry.getCreatedAt().getEpochSecond();
        long remaining = RESEND_COOLDOWN_SECONDS - elapsed;
        return remaining > 0 ? (int) remaining : 0;
    }

    public boolean canResend(String identifier) {
        return getResendCooldownRemaining(identifier) <= 0;
    }

    @org.springframework.transaction.annotation.Transactional
    public String prepareOtpCode(String email) {
        if (email == null || email.trim().isEmpty()) {
            throw new IllegalArgumentException("E-poçt ünvanı boş ola bilməz.");
        }
        String cleanEmail = email.trim();
        return generateAndStoreOtp(null, cleanEmail);
    }

    public String sendOtpCode(String email) {
        String code = prepareOtpCode(email);
        sendOtpCode(email.trim(), "Müştəri", code);
        return code;
    }

    public void sendOtpCode(String email, String code) {
        sendOtpCode(email, "Müştəri", code);
    }

    public static void validateGmailSyntaxOrThrow(String email) {
        if (email == null || email.trim().isEmpty()) {
            throw new IllegalArgumentException("Gmail ünvanı boş ola bilməz.");
        }
        String clean = email.trim().toLowerCase();
        int atIdx = clean.indexOf('@');
        if (atIdx <= 0 || atIdx != clean.lastIndexOf('@')) {
            throw new IllegalArgumentException(GMAIL_NOT_FOUND_MESSAGE);
        }
        String local = clean.substring(0, atIdx);
        String domain = clean.substring(atIdx + 1);
        if (!"gmail.com".equals(domain) && !"googlemail.com".equals(domain)) {
            throw new IllegalArgumentException(GMAIL_NOT_FOUND_MESSAGE);
        }
        if (local.length() < 6 || local.length() > 30) {
            throw new IllegalArgumentException(GMAIL_NOT_FOUND_MESSAGE);
        }
        if (local.startsWith(".") || local.endsWith(".") || local.contains("..")) {
            throw new IllegalArgumentException(GMAIL_NOT_FOUND_MESSAGE);
        }
        if (!local.matches("^[a-z0-9.+]+$")) {
            throw new IllegalArgumentException(GMAIL_NOT_FOUND_MESSAGE);
        }
    }

    public GmailVerifyResult checkGmailExistsOnGoogleMx(String email) {
        try {
            validateGmailSyntaxOrThrow(email);
        } catch (IllegalArgumentException ex) {
            return GmailVerifyResult.NOT_FOUND;
        }
        String clean = email.trim().toLowerCase();
        String senderAddr = resolveEffectiveSender();
        if (!senderAddr.isEmpty() && senderAddr.equalsIgnoreCase(clean)) {
            return GmailVerifyResult.NOT_FOUND;
        }
        CachedMxResult cached = verifiedGmailCache.get(clean);
        if (cached != null && !cached.isExpired()) {
            return cached.exists ? GmailVerifyResult.EXISTS : GmailVerifyResult.NOT_FOUND;
        }

        String mailFrom = !senderAddr.isEmpty() ? senderAddr : "noreply@asadovbank.com";
        String[] mxHosts = {
                "gmail-smtp-in.l.google.com",
                "alt1.gmail-smtp-in.l.google.com",
                "alt2.gmail-smtp-in.l.google.com"
        };

        for (String mxHost : mxHosts) {
            try (java.net.Socket socket = new java.net.Socket()) {
                socket.connect(new java.net.InetSocketAddress(mxHost, 25), 3000);
                socket.setSoTimeout(3000);
                java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                java.io.PrintWriter writer = new java.io.PrintWriter(
                        new java.io.OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);

                String greeting = readSmtpResponse(reader);
                if (greeting == null || !greeting.startsWith("220")) {
                    continue;
                }
                writer.print("HELO asadovbank.com\r\n");
                writer.flush();
                String heloResp = readSmtpResponse(reader);
                if (heloResp == null || !heloResp.startsWith("250")) {
                    continue;
                }
                writer.print("MAIL FROM:<" + mailFrom + ">\r\n");
                writer.flush();
                String mailResp = readSmtpResponse(reader);
                if (mailResp == null || !mailResp.startsWith("250")) {
                    continue;
                }
                writer.print("RCPT TO:<" + clean + ">\r\n");
                writer.flush();
                String rcptResp = readSmtpResponse(reader);
                writer.print("QUIT\r\n");
                writer.flush();

                if (rcptResp != null) {
                    if (rcptResp.startsWith("250")) {
                        verifiedGmailCache.put(clean, new CachedMxResult(true));
                        return GmailVerifyResult.EXISTS;
                    }
                    if (isNonExistentSmtpMessage(rcptResp)) {
                        verifiedGmailCache.put(clean, new CachedMxResult(false));
                        log.warn("[AsadovBank Gmail Check] Mövcud olmayan Gmail rədd edildi ({} @ {}): {}", clean, mxHost, rcptResp);
                        return GmailVerifyResult.NOT_FOUND;
                    }
                }
            } catch (Exception ignored) {
                // Növbəti MX serveri yoxlanılır
            }
        }
        return GmailVerifyResult.UNREACHABLE;
    }

    private boolean isNonExistentSmtpMessage(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String lower = text.toLowerCase();
        if (lower.contains("5.1.1")
                || lower.contains("does not exist")
                || lower.contains("no such user")
                || lower.contains("user unknown")
                || lower.contains("unknown user")
                || lower.contains("recipient address rejected")
                || lower.contains("551")
                || lower.contains("553")) {
            return true;
        }
        return !lower.contains("5.7.") && (text.startsWith("550") || lower.contains(" 550 ") || lower.contains(" 550-"));
    }

    private boolean isInvalidRecipientException(Throwable t) {
        Throwable curr = t;
        while (curr != null) {
            if (isNonExistentSmtpMessage(curr.getMessage())) {
                return true;
            }
            if (curr instanceof jakarta.mail.SendFailedException sfe && sfe.getInvalidAddresses() != null && sfe.getInvalidAddresses().length > 0) {
                return true;
            }
            curr = curr.getCause();
        }
        return false;
    }

    private String readSmtpResponse(java.io.BufferedReader reader) throws java.io.IOException {
        String lastLine = null;
        String line;
        while ((line = reader.readLine()) != null) {
            lastLine = line;
            if (line.length() >= 4 && line.charAt(3) == ' ') {
                break;
            }
        }
        return lastLine;
    }

    private boolean isRenderEnvironment() {
        return System.getenv("RENDER") != null || System.getenv("RENDER_SERVICE_ID") != null;
    }

    public void sendOtpCode(String email, String fullName, String code) {
        validateGmailSyntaxOrThrow(email);
        String cleanCode = code != null ? code.trim() : "";
        if (!cleanCode.matches("^\\d{3}$")) {
            throw new IllegalArgumentException("Təsdiq kodu dəqiq 3 rəqəmli olmalıdır.");
        }

        String recipientEmail = email.trim();
        String safeName = (fullName != null && !fullName.trim().isEmpty()) ? fullName.trim() : "Müştəri";
        String effectiveSender = resolveEffectiveSender();
        String effectivePassword = resolveEffectivePassword();

        if (!effectiveSender.isEmpty() && effectiveSender.equalsIgnoreCase(recipientEmail)) {
            throw new IllegalArgumentException(GMAIL_NOT_FOUND_MESSAGE);
        }
        if (effectiveSender.isEmpty() || effectivePassword.isEmpty()) {
            throw new IllegalStateException("SMTP poçt parametrləri konfiqurasiya edilməyib (MAIL_USERNAME / MAIL_PASSWORD).");
        }

        GmailVerifyResult mxCheck = checkGmailExistsOnGoogleMx(recipientEmail);
        if (mxCheck == GmailVerifyResult.NOT_FOUND) {
            throw new IllegalArgumentException(GMAIL_NOT_FOUND_MESSAGE);
        }

        String dedupKey = recipientEmail.toLowerCase() + "|" + cleanCode;
        System.out.println("OTP KODU: " + cleanCode);

        boolean onRender = isRenderEnvironment();
        if (mxCheck == GmailVerifyResult.EXISTS || !onRender) {
            log.info("==> [AsadovBank OTP SMTP] 3 rəqəmli kod ({}) göndərilir: {} (mxCheck={})",
                    cleanCode, recipientEmail, mxCheck);
            try {
                deliverMessage(effectiveSender, effectivePassword, recipientEmail, safeName, cleanCode);
                recentlyDelivered.put(dedupKey, System.currentTimeMillis());
                return;
            } catch (IllegalArgumentException ex) {
                throw ex;
            } catch (Exception ex) {
                if (isInvalidRecipientException(ex)) {
                    verifiedGmailCache.put(recipientEmail.toLowerCase(), new CachedMxResult(false));
                    throw new IllegalArgumentException(GMAIL_NOT_FOUND_MESSAGE);
                }
                throw new RuntimeException("Təsdiq kodu Gmail-ə göndərilə bilmədi: " + ex.getMessage(), ex);
            }
        }

        // Render mühiti (MX port 25 bloklu): həm birbaşa port 587/465 cəhd edilir, həm də lokal SMTP körpüsü üçün outbox-a yazılır
        String jobId = java.util.UUID.randomUUID().toString();
        java.util.concurrent.CompletableFuture<String> relayFuture = new java.util.concurrent.CompletableFuture<>();
        pendingDeliveryFutures.put(jobId, relayFuture);

        Map<String, String> outboxItem = new java.util.HashMap<>();
        outboxItem.put("jobId", jobId);
        outboxItem.put("email", recipientEmail);
        outboxItem.put("fullName", safeName);
        outboxItem.put("code", cleanCode);
        pendingOutbox.put(dedupKey, outboxItem);

        java.util.concurrent.CompletableFuture<String> directFuture = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                deliverMessage(effectiveSender, effectivePassword, recipientEmail, safeName, cleanCode);
                pendingOutbox.remove(dedupKey);
                recentlyDelivered.put(dedupKey, System.currentTimeMillis());
                log.info("==> [AsadovBank Render SMTP] 3 rəqəmli kod ({}) birbaşa Render-dən Gmail-ə göndərildi: {}",
                        cleanCode, recipientEmail);
                return "DELIVERED";
            } catch (Exception ex) {
                if (isInvalidRecipientException(ex)) {
                    verifiedGmailCache.put(recipientEmail.toLowerCase(), new CachedMxResult(false));
                    return "INVALID_GMAIL";
                }
                log.warn("[AsadovBank Render SMTP] Birbaşa SMTP uğursuz oldu: {}", ex.getMessage());
                return "FAILED:" + ex.getMessage();
            }
        });

        try {
            long deadline = System.currentTimeMillis() + 20_000L;
            String lastFailure = null;
            while (System.currentTimeMillis() < deadline) {
                if (relayFuture.isDone()) {
                    String status = relayFuture.getNow("");
                    if ("INVALID_GMAIL".equalsIgnoreCase(status)) {
                        pendingOutbox.remove(dedupKey);
                        throw new IllegalArgumentException(GMAIL_NOT_FOUND_MESSAGE);
                    }
                    if ("DELIVERED".equalsIgnoreCase(status) || "ALREADY_SENT".equalsIgnoreCase(status)) {
                        pendingOutbox.remove(dedupKey);
                        return;
                    }
                    if (status != null && status.startsWith("FAILED")) {
                        lastFailure = status;
                    }
                }
                if (directFuture.isDone()) {
                    String status = directFuture.getNow("");
                    if ("INVALID_GMAIL".equalsIgnoreCase(status)) {
                        pendingOutbox.remove(dedupKey);
                        throw new IllegalArgumentException(GMAIL_NOT_FOUND_MESSAGE);
                    }
                    if ("DELIVERED".equalsIgnoreCase(status)) {
                        pendingOutbox.remove(dedupKey);
                        return;
                    }
                    if (status != null && status.startsWith("FAILED")) {
                        lastFailure = status;
                        if (relayFuture.isDone()) {
                            break;
                        }
                    }
                }
                Thread.sleep(250);
            }
            pendingOutbox.remove(dedupKey);
            if (lastFailure != null && lastFailure.startsWith("FAILED:")) {
                throw new RuntimeException("Təsdiq kodu Gmail-ə göndərilə bilmədi (" + lastFailure.substring(7) + ")");
            }
            throw new RuntimeException("Gmail serveri ilə əlaqə vaxtı bitdi. Zəhmət olmasa bir neçə saniyə sonra yenidən cəhd edin.");
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Gmail göndərişi zamanı xəta baş verdi: " + e.getMessage(), e);
        } finally {
            pendingOutbox.remove(dedupKey);
            pendingDeliveryFutures.remove(jobId);
        }
    }

    public void reportOtpDeliveryResult(String jobId, String status) {
        if (jobId == null) return;
        java.util.concurrent.CompletableFuture<String> future = pendingDeliveryFutures.remove(jobId);
        if (future != null) {
            future.complete(status != null ? status : "DELIVERED");
        }
    }

    public java.util.List<Map<String, String>> drainPendingOutbox() {
        java.util.List<Map<String, String>> list = new java.util.ArrayList<>();
        java.util.Iterator<Map.Entry<String, Map<String, String>>> it = pendingOutbox.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Map<String, String>> entry = it.next();
            list.add(entry.getValue());
            it.remove();
        }
        return list;
    }

    public String verifyAndRelayOtp(String email, String fullName, String code) {
        if (email == null || email.trim().isEmpty() || code == null || !code.trim().matches("^\\d{3}$")) {
            return "INVALID_GMAIL";
        }
        String recipientEmail = email.trim();
        GmailVerifyResult mxCheck = checkGmailExistsOnGoogleMx(recipientEmail);
        if (mxCheck == GmailVerifyResult.NOT_FOUND) {
            log.warn("==> [AsadovBank OTP RELAY] Mövcud olmayan Gmail rədd edildi: {}", recipientEmail);
            return "INVALID_GMAIL";
        }

        String cleanCode = code.trim();
        String safeName = (fullName != null && !fullName.trim().isEmpty()) ? fullName.trim() : "Müştəri";
        String dedupKey = recipientEmail.toLowerCase() + "|" + cleanCode;

        long now = System.currentTimeMillis();
        Long prev = recentlyDelivered.putIfAbsent(dedupKey, now);
        if (prev != null && (now - prev) < 120_000L) {
            return "ALREADY_SENT";
        }
        pendingOutbox.remove(dedupKey);

        String effectiveSender = resolveEffectiveSender();
        String effectivePassword = resolveEffectivePassword();
        try {
            deliverMessage(effectiveSender, effectivePassword, recipientEmail, safeName, cleanCode);
            log.info("==> [AsadovBank OTP RELAY] 3 rəqəmli təsdiq kodu ({}) Gmail-ə uğurla çatdırıldı: {}", cleanCode, recipientEmail);
            return "DELIVERED";
        } catch (Exception ex) {
            recentlyDelivered.remove(dedupKey);
            if (isInvalidRecipientException(ex)) {
                verifiedGmailCache.put(recipientEmail.toLowerCase(), new CachedMxResult(false));
                return "INVALID_GMAIL";
            }
            log.warn("[AsadovBank OTP RELAY XƏTA] {}: {}", recipientEmail, ex.getMessage());
            return "FAILED:" + ex.getMessage();
        }
    }

    public boolean relayOtpIfNotRecentlySent(String email, String fullName, String code) {
        return "DELIVERED".equals(verifyAndRelayOtp(email, fullName, code));
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 2000)
    public void pollRemoteRenderOutbox() {
        if (isRenderEnvironment()) {
            return;
        }
        try {
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create("https://ravanbank.onrender.com/api/auth/pending-otps"))
                    .timeout(java.time.Duration.ofSeconds(15))
                    .GET()
                    .build();
            java.net.http.HttpResponse<String> resp = SHARED_HTTP_CLIENT.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200 && resp.body() != null && resp.body().contains("\"code\"")) {
                com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                java.util.List<Map<String, String>> items = mapper.readValue(
                        resp.body(),
                        new com.fasterxml.jackson.core.type.TypeReference<java.util.List<Map<String, String>>>() {});
                for (Map<String, String> item : items) {
                    String status = verifyAndRelayOtp(item.get("email"), item.get("fullName"), item.get("code"));
                    String jobId = item.get("jobId");
                    if (jobId != null && !jobId.isEmpty()) {
                        String form = "jobId=" + java.net.URLEncoder.encode(jobId, StandardCharsets.UTF_8)
                                + "&status=" + java.net.URLEncoder.encode(status, StandardCharsets.UTF_8);
                        java.net.http.HttpRequest callbackReq = java.net.http.HttpRequest.newBuilder()
                                .uri(java.net.URI.create("https://ravanbank.onrender.com/api/auth/otp-delivery-result"))
                                .timeout(java.time.Duration.ofSeconds(10))
                                .header("Content-Type", "application/x-www-form-urlencoded")
                                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(form))
                                .build();
                        SHARED_HTTP_CLIENT.sendAsync(callbackReq, java.net.http.HttpResponse.BodyHandlers.ofString());
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    public void sendVerificationCode(String toEmail, String fullName, String code) {
        sendOtpCode(toEmail, fullName, code);
    }

    public void sendOtpCodeAsync(String email, String fullName, String code) {
        sendOtpCode(email, fullName, code);
    }

    public void sendVerificationCodeAsync(String toEmail, String fullName, String code) {
        sendOtpCode(toEmail, fullName, code);
    }

    private void deliverMessage(String effectiveSender,
                                String effectivePassword,
                                String recipientEmail,
                                String safeName,
                                String cleanCode) {
        Exception primaryException = null;
        String subject = "Təsdiq Kodu: " + cleanCode;
        String plainText = buildPlainText(safeName, cleanCode);
        String htmlText = buildHtmlText(safeName, cleanCode);

        int maxRetries = 2;
        int attempt = 0;

        while (attempt < maxRetries) {
            try {
                JavaMailSender primarySender = (attempt == 0 && defaultMailSender != null)
                        ? defaultMailSender
                        : createSmtpStarttlsSender(587, effectiveSender, effectivePassword);
                sendViaSender(primarySender, effectiveSender, recipientEmail, subject, plainText, htmlText);
                log.info("==> [AsadovBank SMTP] 3 rəqəmli təsdiq kodu ({}) uğurla çatdırıldı (Port 587, cəhd {}): message.setTo({})",
                        cleanCode, attempt + 1, recipientEmail);
                return;
            } catch (Exception e587) {
                primaryException = e587;
                if (isInvalidRecipientException(e587)) {
                    verifiedGmailCache.put(recipientEmail.toLowerCase(), new CachedMxResult(false));
                    throw new IllegalArgumentException(GMAIL_NOT_FOUND_MESSAGE);
                }
                log.warn("[AsadovBank SMTP - Port 587 cəhd {}/{}] {}: {}", attempt + 1, maxRetries, e587.getClass().getSimpleName(), e587.getMessage());

                try {
                    JavaMailSenderImpl smtpsSender = createSmtpsSender(465, effectiveSender, effectivePassword);
                    sendViaSender(smtpsSender, effectiveSender, recipientEmail, subject, plainText, htmlText);
                    log.info("==> [AsadovBank SMTP] 3 rəqəmli təsdiq kodu ({}) uğurla çatdırıldı (Port 465 SMTPS, cəhd {}): message.setTo({})",
                            cleanCode, attempt + 1, recipientEmail);
                    return;
                } catch (Exception e465) {
                    if (isInvalidRecipientException(e465)) {
                        verifiedGmailCache.put(recipientEmail.toLowerCase(), new CachedMxResult(false));
                        throw new IllegalArgumentException(GMAIL_NOT_FOUND_MESSAGE);
                    }
                    log.warn("[AsadovBank SMTP - Port 465 cəhd {}/{}] {}: {}", attempt + 1, maxRetries, e465.getClass().getSimpleName(), e465.getMessage());
                }
            }

            attempt++;
            if (attempt < maxRetries) {
                try {
                    Thread.sleep(1000L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        Throwable rootCause = primaryException;
        while (rootCause != null && rootCause.getCause() != null && rootCause.getCause() != rootCause) {
            rootCause = rootCause.getCause();
        }
        String topClass = primaryException != null ? primaryException.getClass().getSimpleName() : "MailException";
        String rootClass = rootCause != null ? rootCause.getClass().getSimpleName() : topClass;
        String rootMsg = rootCause != null && rootCause.getMessage() != null
                ? rootCause.getMessage()
                : (primaryException != null && primaryException.getMessage() != null ? primaryException.getMessage() : "SMTP bağlantı xətası");
        String exactError = rootClass.equals(topClass)
                ? topClass + ": " + rootMsg
                : topClass + " (" + rootClass + "): " + rootMsg;
        log.error("[AsadovBank SMTP XƏTA] Gmail göndərişi uğursuz oldu -> {}", exactError, primaryException);
        throw new RuntimeException("Gmail SMTP Xətası [" + exactError + "]", primaryException);
    }

    private void sendViaSender(JavaMailSender mailSender,
                               String effectiveSender,
                               String recipientEmail,
                               String subject,
                               String plainText,
                               String htmlText) {
        try {
            MimeMessage mimeMessage = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, true, StandardCharsets.UTF_8.name());
            helper.setFrom(new InternetAddress(effectiveSender, "AsadovBank Təhlükəsizlik", StandardCharsets.UTF_8.name()));
            helper.setReplyTo(effectiveSender);
            helper.setTo(recipientEmail);
            helper.setSubject(subject);
            helper.setText(plainText, htmlText);
            helper.setSentDate(new Date());
            mailSender.send(mimeMessage);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new org.springframework.mail.MailPreparationException("E-poçt mesajı hazırlana bilmədi: " + e.getMessage(), e);
        }
    }

    private String buildPlainText(String safeName, String cleanCode) {
        return "Salam " + safeName + ",\n\n" +
                "AsadovBank hesabınızı təsdiqləmək üçün 3 rəqəmli kodunuz: " + cleanCode + "\n\n" +
                "Zəhmət olmasa bu kodu qeydiyyat səhifəsində müvafiq xanaya daxil edin. " +
                "Əgər bu sorğunu siz etməmisinizsə, bu məktubu nəzərə almayın.\n\n" +
                "Hörmətlə,\n" +
                "AsadovBank dəstək komandası";
    }

    private String buildHtmlText(String safeName, String cleanCode) {
        String escapedName = safeName
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
        return "<!DOCTYPE html>" +
                "<html lang=\"az\"><head><meta charset=\"UTF-8\"></head>" +
                "<body style=\"margin:0;padding:24px;background:#0f172a;font-family:Arial,sans-serif;color:#e2e8f0;\">" +
                "<div style=\"max-width:520px;margin:0 auto;background:#1e293b;border:1px solid #334155;border-radius:16px;padding:28px;\">" +
                "<h2 style=\"margin:0 0 12px 0;color:#38bdf8;font-size:20px;\">AsadovBank Qeydiyyat Təsdiqi</h2>" +
                "<p style=\"margin:0 0 16px 0;font-size:15px;line-height:1.5;\">Hörmətli <strong>" + escapedName + "</strong>,</p>" +
                "<p style=\"margin:0 0 18px 0;font-size:14px;color:#cbd5e1;\">Qeydiyyatınızı tamamlamaq üçün 3 rəqəmli təsdiq kodunuz:</p>" +
                "<div style=\"text-align:center;margin:20px 0;padding:18px;background:#0f172a;border:1px solid #38bdf8;border-radius:12px;\">" +
                "<span style=\"font-size:36px;font-weight:800;letter-spacing:10px;color:#34d399;font-family:monospace;\">" + cleanCode + "</span>" +
                "</div>" +
                "<p style=\"margin:16px 0 0 0;font-size:12px;color:#94a3b8;line-height:1.5;\">Bu 3 rəqəmli kodu heç kimlə bölüşməyin. Kod təsdiqləndikdən sonra AsadovBank hesabınız dərhal aktivləşəcəkdir.</p>" +
                "<hr style=\"border:none;border-top:1px solid #334155;margin:20px 0;\">" +
                "<p style=\"margin:0;font-size:12px;color:#94a3b8;\">Hörmətlə,<br><strong style=\"color:#e2e8f0;\">AsadovBank Təhlükəsizlik Mərkəzi</strong> • 24/7 Dəstək: *1188</p>" +
                "</div></body></html>";
    }

    private JavaMailSenderImpl createSmtpStarttlsSender(int port, String user, String pass) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost("smtp.gmail.com");
        sender.setPort(port);
        sender.setUsername(user);
        sender.setPassword(pass);
        sender.setDefaultEncoding("UTF-8");

        Properties props = sender.getJavaMailProperties();
        props.put("mail.debug", "true");
        props.put("mail.transport.protocol", "smtp");
        props.put("mail.smtp.auth", "true");
        // Hostname avtomatik təyin edilsin (EHLO localhost spam filtrlərinə düşməsin)
        props.put("mail.smtp.starttls.enable", "true");
        props.put("mail.smtp.starttls.required", "true");
        props.put("mail.smtp.ssl.trust", "smtp.gmail.com");
        props.put("mail.smtp.ssl.checkserveridentity", "false");
        props.put("mail.smtp.ssl.protocols", "TLSv1.2 TLSv1.3");
        props.put("mail.smtp.quitwait", "false");
        props.put("mail.smtp.connectiontimeout", "6000");
        props.put("mail.smtp.timeout", "6000");
        props.put("mail.smtp.writetimeout", "6000");
        return sender;
    }

    private JavaMailSenderImpl createSmtpsSender(int port, String user, String pass) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost("smtp.gmail.com");
        sender.setPort(port);
        sender.setUsername(user);
        sender.setPassword(pass);
        sender.setDefaultEncoding("UTF-8");

        Properties props = sender.getJavaMailProperties();
        props.put("mail.debug", "true");
        props.put("mail.transport.protocol", "smtps");
        props.put("mail.smtp.auth", "true");
        // Hostname avtomatik təyin edilsin (EHLO localhost spam filtrlərinə düşməsin)
        props.put("mail.smtp.ssl.enable", "true");
        props.put("mail.smtp.ssl.trust", "smtp.gmail.com");
        props.put("mail.smtp.ssl.checkserveridentity", "false");
        props.put("mail.smtp.ssl.protocols", "TLSv1.2 TLSv1.3");
        props.put("mail.smtps.auth", "true");
        props.put("mail.smtps.ssl.enable", "true");
        props.put("mail.smtps.ssl.trust", "smtp.gmail.com");
        props.put("mail.smtps.ssl.checkserveridentity", "false");
        props.put("mail.smtps.ssl.protocols", "TLSv1.2 TLSv1.3");
        props.put("mail.smtp.connectiontimeout", "6000");
        props.put("mail.smtp.timeout", "6000");
        props.put("mail.smtp.writetimeout", "6000");
        return sender;
    }
}
