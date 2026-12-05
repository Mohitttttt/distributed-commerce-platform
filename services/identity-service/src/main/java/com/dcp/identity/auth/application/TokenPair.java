package com.dcp.identity.auth.application;

/** Access token plus the opaque refresh token that replaces the presented one. */
public record TokenPair(String accessToken, long expiresInSeconds, String refreshToken) {

    @Override
    public String toString() {
        return "TokenPair[accessToken=***, expiresInSeconds=" + expiresInSeconds + ", refreshToken=***]";
    }
}
