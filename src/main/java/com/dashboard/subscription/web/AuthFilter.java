package com.dashboard.subscription.web;

import java.io.IOException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;

import com.dashboard.subscription.config.AuthProperties;
import com.dashboard.subscription.service.JwtService;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;

/**
 * API gate with three modes:
 * <ul>
 * <li>Google-login mode (auth configured): /api/** requires a session JWT; the authenticated
 * user lands in the {@link #USER_ATTRIBUTE} request attribute.</li>
 * <li>Legacy mode (only ACCESS_TOKEN set): the shared X-Access-Token header is required.</li>
 * <li>Open mode (nothing set): everything passes — local development.</li>
 * </ul>
 * Machine calls are honored in every mode: the scheduler's sweep (/api/alerts/check +
 * X-Access-Token) and the budget Pub/Sub push (/api/budget/notify?token=..., query param because
 * push requests cannot set headers). /api/health, /api/auth/login, /api/auth/config, and CORS
 * preflights stay open.
 */
@Slf4j
@Component
public class AuthFilter extends OncePerRequestFilter {

	static final String TOKEN_HEADER = "X-Access-Token";
	static final String USER_ATTRIBUTE = "authUser";
	private static final String BEARER_PREFIX = "Bearer ";

	private final AuthProperties authProperties;
	private final JwtService jwtService;
	private final String accessToken;

	public AuthFilter(AuthProperties authProperties, JwtService jwtService,
			@Value("${dashboard.security.access-token:}") String accessToken) {
		this.authProperties = authProperties;
		this.jwtService = jwtService;
		this.accessToken = accessToken;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		String uri = routedPath(request);
		if (!uri.startsWith("/api/")) {
			return true;
		}
		if ("/api/health".equals(uri) || "/api/auth/login".equals(uri)
				|| "/api/auth/config".equals(uri)) {
			return true;
		}
		return HttpMethod.OPTIONS.matches(request.getMethod());
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
			FilterChain filterChain) throws ServletException, IOException {
		if (isMachineCall(request)) {
			filterChain.doFilter(request, response);
			return;
		}
		if (authProperties.isActive()) {
			JwtService.Verification verification = bearerVerification(request);
			if (verification.valid()) {
				request.setAttribute(USER_ATTRIBUTE, verification.user());
				filterChain.doFilter(request, response);
				return;
			}
			logRejection(request, verification);
			reject(response, "login required");
			return;
		}
		if (!StringUtils.hasText(accessToken)
				|| accessToken.equals(request.getHeader(TOKEN_HEADER))) {
			filterChain.doFilter(request, response);
			return;
		}
		reject(response, "invalid or missing access token");
	}

	private boolean isMachineCall(HttpServletRequest request) {
		if (!StringUtils.hasText(accessToken)) {
			return false;
		}
		String uri = routedPath(request);
		if ("/api/alerts/check".equals(uri)) {
			return accessToken.equals(request.getHeader(TOKEN_HEADER));
		}
		if (uri.startsWith("/api/budget/")) {
			return accessToken.equals(request.getParameter("token"));
		}
		return false;
	}

	/**
	 * The path as Spring MVC routes it: percent-decoded, matrix parameters dropped. The raw
	 * {@code getRequestURI()} must not be used for access decisions — {@code /%61pi/usage} and
	 * {@code /api;x/usage} reach the same controller while not starting with {@code /api/}.
	 */
	private static String routedPath(HttpServletRequest request) {
		StringBuilder path = new StringBuilder();
		for (PathContainer.Element element : ServletRequestPathUtils.parseAndCache(request)
				.pathWithinApplication().elements()) {
			path.append(element instanceof PathContainer.PathSegment segment
					? segment.valueToMatch() : element.value());
		}
		return path.toString();
	}

	private JwtService.Verification bearerVerification(HttpServletRequest request) {
		String header = request.getHeader(HttpHeaders.AUTHORIZATION);
		if (header == null || !header.startsWith(BEARER_PREFIX)) {
			return JwtService.Verification.refused(JwtService.Rejection.MISSING);
		}
		return jwtService.inspect(header.substring(BEARER_PREFIX.length()));
	}

	/**
	 * Every refusal used to look identical from the outside, so a lapsed session was
	 * indistinguishable from an outage. Naming the reason — and, for an expired token, when it
	 * lapsed — makes the next occurrence answerable from the request log alone.
	 */
	private void logRejection(HttpServletRequest request, JwtService.Verification verification) {
		log.info("Session rejected: reason={} uri={} expiresAt={}",
				verification.rejection(), request.getRequestURI(), verification.expiresAt());
	}

	private void reject(HttpServletResponse response, String message) throws IOException {
		response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
		response.setContentType(MediaType.APPLICATION_JSON_VALUE);
		response.getWriter().write("{\"error\":\"" + message + "\"}");
	}
}
