package kryv.server.web;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import kryv.server.Settings;
import kryv.server.auth.Sessions;
import kryv.server.auth.Sessions.Found;
import kryv.server.security.DeviceSignature;
import kryv.server.security.Secrets;
import kryv.server.security.SecurityLog.Event;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Checks the token and the signature of every request, unless its method says that it is open. The
 * signature is what makes a stolen token useless.
 */
@Component
class SignedRequests implements HandlerInterceptor, HandlerMethodArgumentResolver, WebMvcConfigurer {
    private static final Duration SKEW = Duration.ofMinutes(5);
    private static final Pattern TIME = Pattern.compile("[0-9]{13}");
    private static final int NONCE = 16;
    private static final int SIGNATURE = 64;
    private static final int TOKEN = 32;

    private final Sessions sessions;
    private final RateLimiter limiter;
    private final Settings settings;
    private final Clock clock;

    SignedRequests(Sessions sessions, RateLimiter limiter, Settings settings, Clock clock) {
        this.sessions = sessions;
        this.limiter = limiter;
        this.settings = settings;
        this.clock = clock;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this);
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(this);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (request.getDispatcherType() == DispatcherType.ERROR) {
            // Something failed outside the methods. The status is already there, and nobody has to know more.
            return false;
        }
        if (!(handler instanceof HandlerMethod method)) {
            // Errors of these handlers do not reach the one that hides the details.
            response.setStatus(HttpStatus.NOT_FOUND.value());
            return false;
        }
        if (method.hasMethodAnnotation(Open.class)) {
            return true;
        }
        boolean isRenewal = method.hasMethodAnnotation(Renewal.class);
        Found found = check(request, isRenewal);
        // Only after the signature, or somebody with a stolen token could use up the limits of its owner.
        limiter.check(RateLimiter.Kind.DEVICE, found.device().toString());
        limiter.check(RateLimiter.Kind.ACCOUNT, found.account().toString());
        if (method.hasMethodAnnotation(RecentSignIn.class) && !found.isRecent()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "sign_in_again");
        }
        request.setAttribute(Caller.class.getName(), new Caller(found.account(), found.device(), found.session()));
        return true;
    }

    private Found check(HttpServletRequest request, boolean isRenewal) {
        String header = request.getHeader("Authorization");
        String time = request.getHeader("Kryv-Time");
        String nonceText = request.getHeader("Kryv-Nonce");
        String signatureText = request.getHeader("Kryv-Signature");
        if (header == null
                || !header.startsWith("Bearer ")
                || time == null
                || !TIME.matcher(time).matches()
                || nonceText == null
                || signatureText == null
                || !(request instanceof RequestFilter.ReadRequest read)) {
            throw ApiException.session();
        }
        String token = header.substring("Bearer ".length());
        byte[] nonce = decoded(nonceText, NONCE);
        byte[] signature = decoded(signatureText, SIGNATURE);
        decoded(token, TOKEN);

        Found found = (isRenewal ? sessions.findByRefresh(token) : sessions.findByAccess(token))
                .orElseThrow(ApiException::session);
        String query = request.getQueryString();
        String target = request.getRequestURI() + (query == null ? "" : "?" + query);
        String message = DeviceSignature.request(
                settings.origin(), request.getMethod(), target, read.body(), time, nonceText, token);
        if (!DeviceSignature.isValid(found.publicKey(), message, signature)) {
            refuse(Event.BAD_SIGNATURE, found);
            throw ApiException.session();
        }
        // From here on it is the device that asks, so it can be told what is wrong.
        if (found.isDeviceRevoked()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "revoked");
        }
        long now = clock.millis();
        if (Math.abs(now - Long.parseLong(time)) > SKEW.toMillis()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "clock", Map.of("now", now));
        }
        // Twice the skew: a time in the future is valid for longer.
        if (!sessions.useNonce(found.device(), nonce, SKEW.multipliedBy(2))) {
            refuse(Event.REPLAY, found);
            throw ApiException.session();
        }
        // A renewal with a token that was already replaced has to reach the check of reuse.
        boolean isReplaced = isRenewal && found.replacedBy() != null;
        if (found.isExpired() || (found.isRevoked() && !isReplaced)) {
            throw ApiException.session();
        }
        if (!isRenewal) {
            sessions.markUsed(found);
        }
        return found;
    }

    /** Records it, but not so many times that somebody with an old token can fill the log. */
    private void refuse(Event event, Found found) {
        if (found.isDeviceRevoked() || found.isExpired() || (found.isRevoked() && found.replacedBy() == null)) {
            return;
        }
        try {
            limiter.check(RateLimiter.Kind.REFUSAL, found.device().toString());
        } catch (ApiException e) {
            return;
        }
        sessions.refuse(event, found);
    }

    private static byte[] decoded(String text, int size) {
        return Secrets.decode(text).filter(bytes -> bytes.length == size).orElseThrow(ApiException::session);
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.getParameterType() == Caller.class;
    }

    @Override
    public Caller resolveArgument(
            MethodParameter parameter,
            ModelAndViewContainer container,
            NativeWebRequest request,
            WebDataBinderFactory factory) {
        Object caller = request.getAttribute(Caller.class.getName(), NativeWebRequest.SCOPE_REQUEST);
        if (caller instanceof Caller found) {
            return found;
        }
        throw new IllegalStateException("an open method asks who calls");
    }
}
