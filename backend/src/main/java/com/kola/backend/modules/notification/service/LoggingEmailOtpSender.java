package com.kola.backend.modules.notification.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Service;

import java.time.Duration;

/** Development fallback, like {@link LoggingOtpSender}: logs the code instead of sending mail. */
@Slf4j
@Service
@ConditionalOnMissingBean(ignored = LoggingEmailOtpSender.class, value = EmailOtpSender.class)
// Faux en production : sans implémentation réelle, le profil prod refuse de démarrer plutôt que de simuler.
@Profile("!prod")
public class LoggingEmailOtpSender implements EmailOtpSender {

    @Override
    public void sendOtp(String email, String code, Duration ttl) {
        log.warn("[DEV OTP] {} -> code {} (valid {} minutes). Configure a real mail sender.",
                email, code, ttl.toMinutes());
    }
}
