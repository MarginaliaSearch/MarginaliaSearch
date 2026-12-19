package nu.marginalia.api.polar;

import java.io.IOException;

public class PolarUnavailableException extends IOException {
    public PolarUnavailableException(String message) {
        super(message);
    }

    public PolarUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
