package dev.pointsman.gateway.tenancy;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
class AdminPasswordPolicyTest {
    @Test void consistentCharacterAndBcryptByteBounds() {
        for (String value : new String[]{"a", " ".repeat(12), "x".repeat(11), "x".repeat(73), "😀".repeat(19)})
            assertThatThrownBy(() -> AdminPasswordPolicy.requireValid(value)).isInstanceOf(AdminException.class);
        assertThatThrownBy(() -> AdminPasswordPolicy.requireValid(null)).isInstanceOf(AdminException.class);
        for (String value : new String[]{"x".repeat(12), "x".repeat(72), "😀".repeat(18)})
            assertThatCode(() -> AdminPasswordPolicy.requireValid(value)).doesNotThrowAnyException();
    }
}
