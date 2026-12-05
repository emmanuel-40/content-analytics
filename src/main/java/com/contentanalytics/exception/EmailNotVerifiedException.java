package com.contentanalytics.exception;

/**
 * Raised only after a correct password has been supplied, so it never tells an
 * attacker whether an account exists or what state it is in. Carries the address
 * so the client can offer a one-click "resend verification email" action.
 */
public class EmailNotVerifiedException extends RuntimeException {

    private final String email;

    public EmailNotVerifiedException(String email) {
        super("Please verify your email address before signing in.");
        this.email = email;
    }

    public String getEmail() {
        return email;
    }
}
