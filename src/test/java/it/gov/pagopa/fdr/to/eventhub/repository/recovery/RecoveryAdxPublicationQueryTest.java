package it.gov.pagopa.fdr.to.eventhub.repository.recovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.LongStream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

class RecoveryAdxPublicationQueryTest {

  private static final LocalDate DAY = LocalDate.of(2026, 10, 1);

  private static final UUID FIRST =
      UUID.fromString("6fd3e2eb-1d1d-4068-ba74-fa9866141524");

  private static final UUID SECOND =
      UUID.fromString("24fea4e9-c5d3-4d21-b74b-d51be0774d11");

  @ParameterizedTest
  @ValueSource(ints = {5000, 10000})
  void shouldBindEveryPublicationInLargeBatch(int size) throws Exception {
    var publications = ids(size);
    var query = new RecoveryAdxPublicationQuery(DAY, publications, size);
    var values = new com.fasterxml.jackson.databind.ObjectMapper()
        .readTree(query.parameters().get("recoveryPublicationIds"));
    assertEquals(size, values.size());
    assertEquals(publications.get(0).toString(), values.get(0).asText());
    assertEquals(publications.get(size - 1).toString(), values.get(size - 1).asText());
    assertTrue(query.text().contains("| take 10001"));
  }

  @Test
  void shouldRejectBatchConfigurationAbove10000() {
    var publications = List.of(FIRST);
    assertThrows(IllegalArgumentException.class,
        () -> new RecoveryAdxPublicationQuery(DAY, publications, 10001));
  }

  @Test
  void shouldAcceptConfigured250SessionQueryAndKeepResultGuard() {
    var publications = ids(250);
    var query = new RecoveryAdxPublicationQuery(DAY, publications, 250);
    assertTrue(query.parameters().get("recoveryPublicationIds").contains(publications.get(249).toString()));
    assertTrue(query.text().contains("| take 10001"));
  }

  @Test
  void shouldRejectIdsAboveConfiguredLimit() {
    var publications = ids(251);
    assertThrows(IllegalArgumentException.class,
        () -> new RecoveryAdxPublicationQuery(DAY, publications, 250));
  }

  @Test
  void shouldBuildDayAndPublicationParameters() {
    var query =
        new RecoveryAdxPublicationQuery(
            DAY, List.of(FIRST, SECOND));

    assertEquals(
        "2026-10-01T00:00:00Z",
        query.parameters().get("recoveryDay"));

    assertEquals(
        "[\"24fea4e9-c5d3-4d21-b74b-d51be0774d11\","
            + "\"6fd3e2eb-1d1d-4068-ba74-fa9866141524\"]",
        query.parameters().get("recoveryPublicationIds"));
  }

  @Test
  void shouldKeepValuesOutsideQueryTextAndFilterBeforeAggregation() {
    var first =
        new RecoveryAdxPublicationQuery(DAY, List.of(FIRST));

    var second =
        new RecoveryAdxPublicationQuery(
            DAY.plusDays(1), List.of(SECOND));

    assertEquals(first.text(), second.text());
    assertFalse(first.text().contains(FIRST.toString()));
    assertFalse(first.text().contains(DAY.toString()));

    assertTrue(
        first.text().contains(
            "DATA_ESITO_SINGOLO_PAGAMENTO == recoveryDay"));

    assertTrue(first.text().contains("| where UNIQUE_ID in (requestedIds)"));
    assertTrue(first.text().indexOf("| where UNIQUE_ID in (requestedIds)")
        < first.text().indexOf("summarize"));
    assertTrue(first.text().contains("PublicationId = UNIQUE_ID"));
    assertFalse(first.text().contains("tostring("));
    assertFalse(first.text().contains("tolower("));
    assertFalse(first.text().contains("in~"));

    assertTrue(first.text().contains("PublicationId"));
    assertTrue(first.text().contains("| take 10001"));
  }

  @Test
  void shouldBindCanonicalLowercaseUuidEvenWhenInputUsesUppercase() {
    var uppercase = UUID.fromString("6FD3E2EB-1D1D-4068-BA74-FA9866141524");
    var query = new RecoveryAdxPublicationQuery(DAY, List.of(uppercase));
    assertEquals("[\"6fd3e2eb-1d1d-4068-ba74-fa9866141524\"]",
        query.parameters().get("recoveryPublicationIds"));
  }

  @Test
  void shouldDeduplicatePublicationIds() {
    var query =
        new RecoveryAdxPublicationQuery(
            DAY, List.of(FIRST, FIRST));

    assertEquals(
        "[\"" + FIRST + "\"]",
        query.parameters().get("recoveryPublicationIds"));
  }

  @Test
  void shouldSnapshotInputCollection() {
    var ids = new ArrayList<>(List.of(FIRST));

    var query = new RecoveryAdxPublicationQuery(DAY, ids);

    ids.clear();

    assertEquals(
        "[\"" + FIRST + "\"]",
        query.parameters().get("recoveryPublicationIds"));
  }

  @Test
  void shouldRejectEmptyIds() {
    List<UUID> ids = List.of();

    assertThrows(
        IllegalArgumentException.class,
        () -> new RecoveryAdxPublicationQuery(DAY, ids));
  }

  @Test
  void shouldAcceptMaximumBatchSize() {
    var ids = ids(RecoveryAdxPublicationQuery.MAX_PUBLICATIONS);

    var query = new RecoveryAdxPublicationQuery(DAY, ids);

    assertTrue(
        query.parameters()
            .get("recoveryPublicationIds")
            .contains(ids.get(99).toString()));
  }

  @Test
  void shouldRejectOversizedBatch() {
    var ids = ids(RecoveryAdxPublicationQuery.MAX_PUBLICATIONS + 1);

    assertThrows(
        IllegalArgumentException.class,
        () -> new RecoveryAdxPublicationQuery(DAY, ids));
  }

  @Test
  void shouldRejectNullDay() {
    var ids = List.of(FIRST);

    assertThrows(
        NullPointerException.class,
        () -> new RecoveryAdxPublicationQuery(null, ids));
  }

  @Test
  void shouldRejectNullCollection() {
    assertThrows(
        NullPointerException.class,
        () -> new RecoveryAdxPublicationQuery(DAY, null));
  }

  @Test
  void shouldRejectNullPublicationId() {
    var ids = new ArrayList<UUID>();
    ids.add(null);

    assertThrows(
        NullPointerException.class,
        () -> new RecoveryAdxPublicationQuery(DAY, ids));
  }

  @Test
  void shouldExposeImmutableParameters() {
    var query =
        new RecoveryAdxPublicationQuery(DAY, List.of(FIRST));

    var parameters = query.parameters();

    assertThrows(
        UnsupportedOperationException.class,
        () -> parameters.put("recoveryDay", "another-day"));
  }

  private static List<UUID> ids(int count) {
    return LongStream.range(0, count)
        .mapToObj(value -> new UUID(0L, value))
        .toList();
  }
}