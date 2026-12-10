package ch.perimetre.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import ch.perimetre.dossier.Dossier;
import ch.perimetre.dossier.DossierRepository;
import ch.perimetre.dossier.Groupe;
import ch.perimetre.event.EventKind;
import ch.perimetre.event.EventRepository;
import ch.perimetre.event.NewEvent;

/**
 * The dispatcher tells a push that failed for another reason than its token (FCM down: subscribers miss it, the
 * run must go red) from an invalid token (an uninstalled app: routine). Local DB, rolled back.
 */
@SpringBootTest(properties = { "FIREBASE_CREDENTIALS=", "HEALTHCHECK_PING_URL=" })
@AutoConfigureMockMvc
@Transactional
class DispatchFailureIntegrationTest {

    private static final String DOSSIER_ID = "TEST-DISPATCH 000001/1";

    @MockitoBean
    PushSender sender;

    @Autowired
    NotificationDispatcher dispatcher;

    @Autowired
    DossierRepository dossiers;

    @Autowired
    EventRepository events;

    @Autowired
    MockMvc mvc;

    @Test
    void countsFailuresThatAreNotAnInvalidTokenApart() throws Exception {
        dossiers.upsert(List.of(new Dossier(DOSSIER_ID, "APA", "--", "Non renseigné", "pergola", "CHANTIER",
                Groupe.CHANTIER, null, OffsetDateTime.of(2026, 12, 9, 0, 0, 0, 0, ZoneOffset.UTC), null, 6.1425,
                46.1944, List.of())));
        device("dev-token-fcm-down");
        device("dev-token-uninstalled");
        when(sender.send(eq("dev-token-fcm-down"), any())).thenReturn(PushResult.failed("UNAVAILABLE"));
        when(sender.send(eq("dev-token-uninstalled"), any())).thenReturn(PushResult.invalidToken("UNREGISTERED"));
        List<Long> eventIds = events.insert(
                List.of(new NewEvent(DOSSIER_ID, EventKind.GROUPE_CHANGE, Groupe.AUTORISE, Groupe.CHANTIER)));

        NotificationDispatcher.DispatchResult result = dispatcher.dispatch(eventIds);

        assertThat(result.notifications()).isEqualTo(2);
        assertThat(result.pushes()).isZero();
        assertThat(result.pushErrors()).isEqualTo(2);
        assertThat(result.sendFailures()).isEqualTo(1);
    }

    private void device(String token) throws Exception {
        String body = """
                {"push_token": "%s", "platform": "ios", "lat": 46.1934, "lng": 6.1425, "radius_m": 300}
                """.formatted(token);
        mvc.perform(post("/subscriptions").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
    }
}
