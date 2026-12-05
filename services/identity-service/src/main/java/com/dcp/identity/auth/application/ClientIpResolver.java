package com.dcp.identity.auth.application;

import com.dcp.identity.config.IdentityProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * The client address used for throttling and audit. Behind the gateway it is the configured header
 * ({@code X-Real-IP}), which the gateway always overwrites with the connecting client's address;
 * Identity is not reachable from outside the backend network otherwise. A malformed value falls
 * back to the socket address.
 */
@Component
public class ClientIpResolver {

    private static final Pattern IP = Pattern.compile("[0-9A-Fa-f:.]{2,45}");

    private final String header;

    public ClientIpResolver(IdentityProperties properties) {
        this.header = properties.clientIpHeader();
    }

    public String resolve(HttpServletRequest request) {
        String forwarded = request.getHeader(header);
        if (forwarded != null && IP.matcher(forwarded.strip()).matches()) {
            return forwarded.strip();
        }
        return request.getRemoteAddr();
    }
}
