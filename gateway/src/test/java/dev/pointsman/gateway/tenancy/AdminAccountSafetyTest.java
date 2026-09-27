package dev.pointsman.gateway.tenancy;
import dev.pointsman.gateway.identity.IdentityAdminService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class AdminAccountSafetyTest {
 final AdminAccountRepository repository = mock(AdminAccountRepository.class);
 final PasswordEncoder encoder = mock(PasswordEncoder.class);
 final AdminAuditor audit = mock(AdminAuditor.class);
 final IdentityAdminService identity = mock(IdentityAdminService.class);
 final AdminAccountService service = new AdminAccountService(repository, encoder, audit, identity);
 final UUID id = UUID.randomUUID();
 final AdminAccount target = new AdminAccount("target", "hash", Role.ADMIN);
 @AfterEach void clear() { SecurityContextHolder.clearContext(); }
 void seed(List<AdminAccount> admins) { when(repository.lockGlobalAdministrators()).thenReturn(admins); when(repository.findById(id)).thenReturn(Optional.of(target)); }
 @Test void refusesLastAdministratorBeforeMutationOrAudit() {
  seed(List.of(target));
  assertThatThrownBy(() -> service.updateUser(id, false, null)).isInstanceOf(AdminException.class).hasMessageContaining("At least one");
  assertThat(target.isEnabled()).isTrue(); verify(repository, never()).save(any()); verifyNoInteractions(audit, identity);
 }
 @Test void refusesSelfDisableEvenWithAnotherAdministrator() {
  seed(List.of(target, new AdminAccount("other", "hash", Role.ADMIN)));
  SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("target", "unused", List.of()));
  assertThatThrownBy(() -> service.updateUser(id, false, null)).hasMessageContaining("own signed-in"); verify(repository, never()).save(any());
 }
 @Test void locksBeforeLoadingAndAllowsDisablingAnotherAdministrator() {
  seed(List.of(target, new AdminAccount("other", "hash", Role.ADMIN))); when(repository.save(target)).thenReturn(target);
  service.updateUser(id, false, null);
  var order = inOrder(repository); order.verify(repository).lockGlobalAdministrators(); order.verify(repository).findById(id);
  assertThat(target.isEnabled()).isFalse(); verify(identity).invalidateKeysOwnedBy(id);
 }
 @Test void disabledAdministratorDoesNotCountAsRecoveryAccess() {
  var disabled = new AdminAccount("disabled", "hash", Role.ADMIN); disabled.setEnabled(false); seed(List.of(target, disabled));
  assertThatThrownBy(() -> service.updateUser(id, false, null)).hasMessageContaining("At least one");
 }
 @Test void rejectsBlankShortAndOversizePasswordsWithoutChanges() {
  when(repository.findById(id)).thenReturn(Optional.of(target));
  for (String password : List.of("", "short", "x".repeat(73), "界".repeat(25))) assertThatThrownBy(() -> service.updateUser(id, null, password)).isInstanceOf(AdminException.class);
  verifyNoInteractions(encoder, audit, identity); verify(repository, never()).save(any());
 }
 @Test void passwordChangeDoesNotLockAdministratorInventoryOrAuditTheSecret() {
  when(repository.findById(id)).thenReturn(Optional.of(target)); when(repository.save(target)).thenReturn(target);
  when(encoder.encode("new-password-123")).thenReturn("new-hash"); service.updateUser(id, null, "new-password-123");
  verify(repository, never()).lockGlobalAdministrators(); assertThat(target.getPasswordHash()).isEqualTo("new-hash");
  verify(audit).record("account.update", "ADMIN_ACCOUNT", id, java.util.Map.of("username", "target", "password_changed", true));
 }
}
