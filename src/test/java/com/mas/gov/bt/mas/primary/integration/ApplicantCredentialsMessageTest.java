package com.mas.gov.bt.mas.primary.integration;

import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ApplicantCredentialsMessageTest {

    private static final String SITE = "https://dgm.systems.gov.bt";
    private static final String PASSWORD = "MAS_aB1@#$%!xyz9";

    private final JavaMailSender sender = mock(JavaMailSender.class);
    private final RestTemplate rest = mock(RestTemplate.class);
    private final NotificationClient client = new NotificationClient(sender, rest);

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(client, "frontendBaseUrl", SITE);
        ReflectionTestUtils.setField(client, "emailEnabled", true);
        ReflectionTestUtils.setField(client, "fromAddress", "mas@test.bt");
        ReflectionTestUtils.setField(client, "fromName", "MAS");
        ReflectionTestUtils.setField(client, "smsEnabled", true);
        ReflectionTestUtils.setField(client, "smsBaseUrl", "http://sms.test/push.php");
        ReflectionTestUtils.setField(client, "smsCountryCode", "975");
    }

    @Test
    void smsCarriesCredentialsAndLinkIntact() {
        client.sendApplicantAccountCredentialsSms("17123456", "C12345", PASSWORD);

        ArgumentCaptor<URI> uri = ArgumentCaptor.forClass(URI.class);
        verify(rest).getForObject(uri.capture(), eq(String.class));
        String query = uri.getValue().getRawQuery();
        String msg = URLDecoder.decode(query.substring(query.indexOf("msg=") + 4), StandardCharsets.UTF_8);
        assertEquals("Congratulations, you are successfully registered in the Mines Administration System.\n\n"
                + "Your login credentials:\n\n"
                + "Username:\nC12345\n\n"
                + "Temporary Password:\n" + PASSWORD + "\n\n"
                + "Visit: " + SITE + "\nto login. Please change your password after you log in.", msg);
    }

    @Test
    void emailShowsCredentialsAndLoginLink() throws Exception {
        when(sender.createMimeMessage()).thenReturn(new MimeMessage((Session) null));

        client.sendApplicantAccountCredentialsEmail("a@b.bt", "ABC Pvt Ltd", "REGISTERED_COMPANY", PASSWORD, "C12345");

        ArgumentCaptor<MimeMessage> mail = ArgumentCaptor.forClass(MimeMessage.class);
        verify(sender).send(mail.capture());
        mail.getValue().saveChanges();
        String html = text(mail.getValue());
        assertTrue(html.contains("Congratulations, you are successfully registered"));
        assertTrue(html.contains("C12345"));
        assertTrue(html.contains(PASSWORD));
        assertTrue(html.contains("<a href=\"" + SITE + "/auth/citizenslogin\">" + SITE + "</a>"));
    }

    private static String text(Part part) throws Exception {
        Object content = part.getContent();
        if (content instanceof Multipart multipart) {
            StringBuilder all = new StringBuilder();
            for (int i = 0; i < multipart.getCount(); i++) {
                all.append(text(multipart.getBodyPart(i)));
            }
            return all.toString();
        }
        return String.valueOf(content);
    }
}
