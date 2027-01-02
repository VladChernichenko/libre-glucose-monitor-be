package che.glucosemonitorbe.service;

import che.glucosemonitorbe.entity.UserTokenWatermark;
import che.glucosemonitorbe.repository.TokenBlacklistRepository;
import che.glucosemonitorbe.repository.UserTokenWatermarkRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Writing the logout-all watermark that {@link TokenBlacklistService#isRevokedByLogoutAll} checks. */
@ExtendWith(MockitoExtension.class)
class TokenBlacklistServiceLogoutAllTest {

    @Mock TokenBlacklistRepository blacklist;
    @Mock UserTokenWatermarkRepository watermarks;

    private TokenBlacklistService service() {
        return new TokenBlacklistService(blacklist, watermarks);
    }

    @Test
    void writesAMillisecondWatermarkJustPastNowSoTokensFromThisMillisecondAreRevokedToo() {
        when(watermarks.findById("alice")).thenReturn(Optional.empty());
        long before = System.currentTimeMillis();

        Instant watermark = service().revokeAllSessions(" alice ");

        ArgumentCaptor<UserTokenWatermark> saved = ArgumentCaptor.forClass(UserTokenWatermark.class);
        verify(watermarks).save(saved.capture());
        assertThat(saved.getValue().getUsername()).isEqualTo("alice");
        assertThat(saved.getValue().getTokensValidAfter()).isEqualTo(watermark);
        assertThat(watermark.truncatedTo(ChronoUnit.MILLIS)).isEqualTo(watermark);
        assertThat(watermark.toEpochMilli()).isGreaterThan(before);
        assertThat(watermark.toEpochMilli()).isLessThanOrEqualTo(System.currentTimeMillis() + 1);
    }

    @Test
    void tokensIssuedUpToNowAreRevokedAndLaterOnesAreNot() {
        when(watermarks.findById("alice")).thenReturn(Optional.empty());
        TokenBlacklistService service = service();
        Instant issuedNow = Instant.ofEpochMilli(System.currentTimeMillis());

        Instant watermark = service.revokeAllSessions("alice");
        when(watermarks.findById("alice")).thenReturn(Optional.of(new UserTokenWatermark("alice", watermark)));

        assertThat(service.isRevokedByLogoutAll("alice", issuedNow)).isTrue();
        assertThat(service.isRevokedByLogoutAll("alice", issuedNow.minus(365, ChronoUnit.DAYS))).isTrue();
        assertThat(service.isRevokedByLogoutAll("alice", null)).isTrue();
        assertThat(service.isRevokedByLogoutAll("alice", watermark)).isFalse();
        assertThat(service.isRevokedByLogoutAll("bob", issuedNow)).isFalse();
    }

    @Test
    void theWatermarkNeverMovesBackward() {
        Instant later = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MILLIS);
        when(watermarks.findById("alice")).thenReturn(Optional.of(new UserTokenWatermark("alice", later)));

        assertThat(service().revokeAllSessions("alice")).isEqualTo(later);
    }

    @Test
    void aBlankUsernameIsRejected() {
        assertThatThrownBy(() -> service().revokeAllSessions(" ")).isInstanceOf(IllegalArgumentException.class);
    }
}
