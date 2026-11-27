package dev.pointsman.gateway.config;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.tenancy.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
class AdminSessionFreshnessFilterTest {
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }
    @Test @SuppressWarnings("unchecked") void databaseFailureDoesNotAuthorizeCachedSession() throws Exception {
        var state = mock(AdminSessionState.class);
        ObjectProvider<AdminSessionState> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(state);
        var principal = GatewayUserPrincipal.from(new AdminAccount("fixture", "hash", Role.ADMIN));
        when(state.current(principal)).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("fixture outage"));
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                principal, null, principal.getAuthorities()));
        var request = new MockHttpServletRequest("GET", "/admin/auth/me");
        request.setServletPath("/admin/auth/me");request.getSession().setAttribute(AdminSessionState.ATTRIBUTE, "old");
        var response = new MockHttpServletResponse();var chain = new MockFilterChain();
        new AdminSessionFreshnessFilter(provider, new ObjectMapper()).doFilter(request,response,chain);
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(chain.getRequest()).isNull();
        assertThat(response.getContentAsString()).doesNotContain("fixture outage");
    }
}
