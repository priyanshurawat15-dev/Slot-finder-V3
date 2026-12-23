package in.quickslot.shared;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

@RestControllerAdvice
public class ApiErrors {
  private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

  @ExceptionHandler(ApiException.class)
  public ResponseEntity<?> application(ApiException error) {
    return ResponseEntity.status(error.status()).body(Map.of("detail", error.getMessage()));
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  public ResponseEntity<?> validation(MethodArgumentNotValidException error) {
    var details =
        error.getBindingResult().getFieldErrors().stream()
            .map(field -> field.getField() + ": " + field.getDefaultMessage())
            .toList();
    return ResponseEntity.unprocessableEntity().body(Map.of("detail", details));
  }

  @ExceptionHandler({
    MethodArgumentTypeMismatchException.class,
    HttpMessageNotReadableException.class
  })
  public ResponseEntity<?> malformed(Exception error) {
    return ResponseEntity.badRequest()
        .body(Map.of("detail", "Invalid request format. Check field names, types, and date/time values."));
  }

  @ExceptionHandler(DataIntegrityViolationException.class)
  public ResponseEntity<?> conflict(DataIntegrityViolationException error) {
    log.warn("Data integrity conflict: {}", error.getClass().getSimpleName());
    return ResponseEntity.status(409)
        .body(Map.of("detail", "A conflicting record already exists. Refresh and try again."));
  }

  @ExceptionHandler(MaxUploadSizeExceededException.class)
  public ResponseEntity<?> tooLarge(MaxUploadSizeExceededException error) {
    return ResponseEntity.status(413).body(Map.of("detail", "Upload exceeds 20 MB."));
  }

  @ExceptionHandler(TransientDataAccessException.class)
  public ResponseEntity<?> retryable(TransientDataAccessException error) {
    log.warn("Transient database error: {}", error.getClass().getSimpleName());
    return ResponseEntity.status(503)
        .header("Retry-After", "1")
        .body(Map.of("detail", "Another scheduling change is being processed. Try again."));
  }
}
