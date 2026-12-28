package io.github.kraloveckey.keycloak.googleworkspace.google;

/** A Google call or the credentials for it failed; the message is meant for the administrator. */
public class GoogleException extends Exception {

	private static final long serialVersionUID = 1L;

	private final boolean unavailable;

	public GoogleException(String message) {
		this(message, false);
	}

	/** @param unavailable the next request would fail too: Google cannot be reached or refuses the login */
	public GoogleException(String message, boolean unavailable) {
		super(message);
		this.unavailable = unavailable;
	}

	public GoogleException(String message, Throwable cause) {
		super(message, cause);
		this.unavailable = true;
	}

	public boolean unavailable() {
		return unavailable;
	}
}
