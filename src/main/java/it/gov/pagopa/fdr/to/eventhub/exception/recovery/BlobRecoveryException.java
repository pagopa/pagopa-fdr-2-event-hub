package it.gov.pagopa.fdr.to.eventhub.exception.recovery;

public final class BlobRecoveryException extends IllegalStateException {

  private static final long serialVersionUID = 1L;

  public BlobRecoveryException(Throwable cause) {
    super("Error processing blob recovery", cause);
  }
}
