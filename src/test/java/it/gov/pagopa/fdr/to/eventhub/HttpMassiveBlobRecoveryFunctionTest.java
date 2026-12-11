package it.gov.pagopa.fdr.to.eventhub;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

import com.azure.messaging.eventhubs.EventHubProducerClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.azure.functions.ExecutionContext;
import com.microsoft.azure.functions.HttpRequestMessage;
import com.microsoft.azure.functions.HttpResponseMessage;
import com.microsoft.azure.functions.HttpStatus;
import it.gov.pagopa.fdr.to.eventhub.model.fdr1.BlobFileData;
import it.gov.pagopa.fdr.to.eventhub.model.fdr1.FlussoRendicontazione;
import it.gov.pagopa.fdr.to.eventhub.model.fdr3.Flow;
import it.gov.pagopa.fdr.to.eventhub.parser.FDR1XmlStAXParser;
import it.gov.pagopa.fdr.to.eventhub.util.CommonUtil;
import it.gov.pagopa.fdr.to.eventhub.util.SampleContentFileUtil;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.Logger;
import com.azure.storage.blob.BlobClient;
import it.gov.pagopa.fdr.to.eventhub.service.recovery.BlobTagService;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class HttpMassiveBlobRecoveryFunctionTest {

  private static final ObjectMapper objectMapper = new ObjectMapper();
  private final AtomicReference<HttpStatus> statusToReturn = new AtomicReference<>();

  private HttpMassiveBlobRecoveryFunction function;
  private HttpResponseMessage.Builder mockResponseBuilder;
  private HttpResponseMessage mockResponse;

  @Mock private EventHubProducerClient mockEventHubClientFlowTx;
  @Mock private EventHubProducerClient mockEventHubClientReportedIUV;
  @Mock private FDR1XmlStAXParser mockFDR1XmlParser;
  @Mock private ExecutionContext mockContext;
  @Mock private HttpRequestMessage<Optional<String>> mockRequest;
  @Mock private BlobTagService blobTagService;
  @Mock private BlobClient mockBlobClient;

  @BeforeEach
  void setUp() {
    function =
        new HttpMassiveBlobRecoveryFunction(
            mockEventHubClientFlowTx, mockEventHubClientReportedIUV, mockFDR1XmlParser, blobTagService);

    mockResponseBuilder = mock(HttpResponseMessage.Builder.class);
    mockResponse = mock(HttpResponseMessage.class);

    lenient()
        .when(mockResponseBuilder.header(anyString(), anyString()))
        .thenReturn(mockResponseBuilder);
    lenient().when(mockResponseBuilder.body(any())).thenReturn(mockResponseBuilder);
    lenient()
        .when(mockResponseBuilder.build())
        .thenAnswer(
            invocation -> {
              when(mockResponse.getStatus()).thenReturn(statusToReturn.get());
              return mockResponse;
            });

    lenient()
        .when(mockRequest.createResponseBuilder(any(HttpStatus.class)))
        .thenReturn(mockResponseBuilder);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "", // Empty body
        "invalid json", // Invalid JSON format
        "{\"fileName\": \"test.xml\"}", // Missing 'container' field
        "{\"fileName\": \"test.xml\", \"container\": \"fdr1-flows\", \"dateFrom\": \"2025-02-20\","
            + " \"dateTo\": \"2025-02-20\"}" // Mutually exclusive filename and data fields
      })
  void testInvalidRequests(String requestBody) {
    statusToReturn.set(HttpStatus.BAD_REQUEST);
    when(mockRequest.getBody())
        .thenReturn(Optional.ofNullable(requestBody.isEmpty() ? null : requestBody));

    HttpResponseMessage response = function.run(mockRequest, mockContext);

    assertEquals(HttpStatus.BAD_REQUEST, response.getStatus());
  }

  @Test
  void testMissingMetadata() throws Exception {

    when(mockResponse.getStatus()).thenReturn(HttpStatus.UNPROCESSABLE_ENTITY);

    String requestBody =
        objectMapper.writeValueAsString(Map.of("fileName", "test.xml", "container", "fdr1-flows"));
    when(mockRequest.getBody()).thenReturn(Optional.of(requestBody));

    // empty metadata
    Map<String, String> metadata = new HashMap<>();
    BlobFileData mockBlobFileData =
        new BlobFileData(
            "fileName",
            SampleContentFileUtil.createGzipCompressedData(new byte[] {1, 2, 3}.toString()),
            metadata,
            new ArrayList<>());

    try (MockedStatic<CommonUtil> mockedUtil = mockStatic(CommonUtil.class)) {
      mockedUtil
          .when(() -> CommonUtil.getBlobFile(anyString(), anyString(), anyString(), any()))
          .thenReturn(mockBlobFileData);

      mockedUtil
          .when(() -> CommonUtil.unprocessableEntity(any(HttpRequestMessage.class), anyString()))
          .thenReturn(mockResponse);
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("fileName")))
          .thenReturn("test.xml");
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("container")))
          .thenReturn("fdr1-flows");

      HttpResponseMessage response = function.run(mockRequest, mockContext);

      assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, response.getStatus());
      verifyNoInteractions(blobTagService);

      mockedUtil.verify(
          () -> CommonUtil.getBlobClient(
              anyString(), anyString(), anyString()),
          never());

    }
  }

  @Test
  void testFDR1FilenameRequestOK() throws Exception {

    when(mockResponse.getStatus()).thenReturn(HttpStatus.OK);

    String requestBody =
        objectMapper.writeValueAsString(Map.of("fileName", "test.xml", "container", "fdr1-flows"));
    when(mockRequest.getBody()).thenReturn(Optional.of(requestBody));

    Map<String, String> metadata = new HashMap<>();
    metadata.put("key", "value");
    BlobFileData mockBlobFileData =
        new BlobFileData(
            "test.xml",
            SampleContentFileUtil.createGzipCompressedData(new byte[] {1, 2, 3}.toString()),
            metadata,
            new ArrayList<>());
    FlussoRendicontazione mockFlusso = mock(FlussoRendicontazione.class);
    when(mockFDR1XmlParser.parseXmlStream(any(InputStream.class))).thenReturn(mockFlusso);

    try (MockedStatic<CommonUtil> mockedUtil = mockStatic(CommonUtil.class)) {
      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendFlowEvent", true))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendPaymentEvent", true))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.getBlobFile(anyString(), anyString(), anyString(), any()))
          .thenReturn(mockBlobFileData);
      mockedUtil.when(() -> CommonUtil.validateBlobMetadata(any())).thenReturn(true);
      mockedUtil
          .when(
              () ->
                  CommonUtil.processXmlBlobAndSendToEventHub(
                      any(), any(), any(), any(), anyBoolean(), anyBoolean()))
          .thenReturn(true);
      mockedUtil
          .when(() -> CommonUtil.ok(any(HttpRequestMessage.class), anyString()))
          .thenReturn(mockResponse);
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("fileName")))
          .thenReturn("test.xml");
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("container")))
          .thenReturn("fdr1-flows");
      mockedUtil
          .when(() -> CommonUtil.getBlobClient(
              "FDR_SA_CONNECTION_STRING", "fdr1-flows", "test.xml"))
          .thenReturn(mockBlobClient);


      HttpResponseMessage response = function.run(mockRequest, mockContext);

      assertEquals(HttpStatus.OK, response.getStatus());
      verify(blobTagService)
          .removeBlobProcessingTags(mockBlobClient, "FDR1");
    }
  }

  @Test
  void testFDR1DateRangeRequestOK() throws Exception {

    when(mockResponse.getStatus()).thenReturn(HttpStatus.OK);

    String requestBody =
        objectMapper.writeValueAsString(
            Map.of("dateFrom", "2025-04-02", "dateTo", "2025-04-05", "container", "fdr1-flows"));
    when(mockRequest.getBody()).thenReturn(Optional.of(requestBody));

    Map<String, String> metadata = new HashMap<>();
    metadata.put("key", "value");
    BlobFileData mockBlobFileData =
        new BlobFileData(
            "test.xml",
            SampleContentFileUtil.createGzipCompressedData(new byte[] {1, 2, 3}.toString()),
            metadata,
            new ArrayList<>());
    FlussoRendicontazione mockFlusso = mock(FlussoRendicontazione.class);
    when(mockFDR1XmlParser.parseXmlStream(any(InputStream.class))).thenReturn(mockFlusso);

    try (MockedStatic<CommonUtil> mockedUtil = mockStatic(CommonUtil.class)) {
      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendFlowEvent", true))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendPaymentEvent", true))
          .thenReturn(true);
      mockedUtil
          .when(
              () ->
                  CommonUtil.getBlobFilesInDateRange(
                      anyString(),
                      anyString(),
                      anyString(),
                      any(LocalDate.class),
                      any(LocalDate.class),
                      any(Logger.class)))
          .thenReturn(Arrays.asList(mockBlobFileData));
      mockedUtil.when(() -> CommonUtil.validateBlobMetadata(any())).thenReturn(true);
      mockedUtil
          .when(
              () ->
                  CommonUtil.processXmlBlobAndSendToEventHub(
                      any(), any(), any(), any(), anyBoolean(), anyBoolean()))
          .thenReturn(true);
      mockedUtil
          .when(() -> CommonUtil.ok(any(HttpRequestMessage.class), anyString()))
          .thenReturn(mockResponse);
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("container")))
          .thenReturn("fdr1-flows");
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("dateFrom")))
          .thenReturn("2025-04-02");
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("dateTo")))
          .thenReturn("2025-04-05");
      mockedUtil
          .when(() -> CommonUtil.getBlobClient(
              "FDR_SA_CONNECTION_STRING", "fdr1-flows", "test.xml"))
          .thenReturn(mockBlobClient);

      HttpResponseMessage response = function.run(mockRequest, mockContext);

      assertEquals(HttpStatus.OK, response.getStatus());
      verify(blobTagService)
          .removeBlobProcessingTags(mockBlobClient, "FDR1");
    }
  }

  @Test
  void testFDR3FilenameRequestOK() throws Exception {

    when(mockResponse.getStatus()).thenReturn(HttpStatus.OK);

    String requestBody =
        objectMapper.writeValueAsString(Map.of("fileName", "test.json", "container", "fdr3-flows"));
    when(mockRequest.getBody()).thenReturn(Optional.of(requestBody));

    Map<String, String> metadata = new HashMap<>();
    metadata.put("key", "value");
    BlobFileData mockBlobFileData =
        new BlobFileData(
            "test.json",
            SampleContentFileUtil.createGzipCompressedData(new byte[] {1, 2, 3}.toString()),
            metadata,
            new ArrayList<>());

    try (MockedStatic<CommonUtil> mockedUtil = mockStatic(CommonUtil.class)) {
      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendFlowEvent", true))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendPaymentEvent", true))
          .thenReturn(true);
      mockedUtil
          .when(() -> CommonUtil.getBlobFile(anyString(), anyString(), anyString(), any()))
          .thenReturn(mockBlobFileData);
      mockedUtil.when(() -> CommonUtil.validateBlobMetadata(any())).thenReturn(true);
      mockedUtil.when(() -> CommonUtil.parseJSON(any())).thenReturn(mock(Flow.class));
      mockedUtil
          .when(
              () ->
                  CommonUtil.processJsonBlobAndSendToEventHub(
                      any(), any(), any(), any(), anyBoolean(), anyBoolean()))
          .thenReturn(true);
      mockedUtil
          .when(() -> CommonUtil.ok(any(HttpRequestMessage.class), anyString()))
          .thenReturn(mockResponse);
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("container")))
          .thenReturn("fdr3-flows");
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("fileName")))
          .thenReturn("test.json");
      mockedUtil
          .when(() -> CommonUtil.getBlobClient(
              "FDR_SA_CONNECTION_STRING", "fdr3-flows", "test.json"))
          .thenReturn(mockBlobClient);

      HttpResponseMessage response = function.run(mockRequest, mockContext);

      assertEquals(HttpStatus.OK, response.getStatus());
      verify(blobTagService)
          .removeBlobProcessingTags(mockBlobClient, "FDR3");
    }
  }

  @Test
  void testFDR3DateRangeRequestOK() throws Exception {

    when(mockResponse.getStatus()).thenReturn(HttpStatus.OK);

    String requestBody =
        objectMapper.writeValueAsString(
            Map.of("dateFrom", "2025-04-02", "dateTo", "2025-04-05", "container", "fdr3-flows"));
    when(mockRequest.getBody()).thenReturn(Optional.of(requestBody));

    Map<String, String> metadata = new HashMap<>();
    metadata.put("key", "value");
    BlobFileData mockBlobFileData =
        new BlobFileData(
            "test.json",
            SampleContentFileUtil.createGzipCompressedData(new byte[] {1, 2, 3}.toString()),
            metadata,
            new ArrayList<>());

    try (MockedStatic<CommonUtil> mockedUtil = mockStatic(CommonUtil.class)) {
      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendFlowEvent", true))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendPaymentEvent", true))
          .thenReturn(true);
      mockedUtil
          .when(
              () ->
                  CommonUtil.getBlobFilesInDateRange(
                      anyString(),
                      anyString(),
                      anyString(),
                      any(LocalDate.class),
                      any(LocalDate.class),
                      any(Logger.class)))
          .thenReturn(Arrays.asList(mockBlobFileData));
      mockedUtil.when(() -> CommonUtil.validateBlobMetadata(any())).thenReturn(true);
      mockedUtil.when(() -> CommonUtil.parseJSON(any())).thenReturn(mock(Flow.class));
      mockedUtil
          .when(
              () ->
                  CommonUtil.processJsonBlobAndSendToEventHub(
                      any(), any(), any(), any(), anyBoolean(), anyBoolean()))
          .thenReturn(true);
      mockedUtil
          .when(() -> CommonUtil.ok(any(HttpRequestMessage.class), anyString()))
          .thenReturn(mockResponse);
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("container")))
          .thenReturn("fdr3-flows");
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("dateFrom")))
          .thenReturn("2025-04-02");
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("dateTo")))
          .thenReturn("2025-04-05");
      mockedUtil
          .when(() -> CommonUtil.getBlobClient(
              "FDR_SA_CONNECTION_STRING", "fdr3-flows", "test.json"))
          .thenReturn(mockBlobClient);

      HttpResponseMessage response = function.run(mockRequest, mockContext);

      assertEquals(HttpStatus.OK, response.getStatus());
      verify(blobTagService)
          .removeBlobProcessingTags(mockBlobClient, "FDR3");
    }
  }

  @Test
  void testEventHubProcessingFailure() throws Exception {

    when(mockResponse.getStatus()).thenReturn(HttpStatus.MULTI_STATUS);

    String requestBody =
        objectMapper.writeValueAsString(
            Map.of("dateFrom", "2025-04-02", "dateTo", "2025-04-05", "container", "fdr1-flows"));
    when(mockRequest.getBody()).thenReturn(Optional.of(requestBody));

    Map<String, String> metadata = new HashMap<>();
    metadata.put("key", "value");
    BlobFileData mockBlobFileData =
        new BlobFileData(
            "test.xml",
            SampleContentFileUtil.createGzipCompressedData(new byte[] {1, 2, 3}.toString()),
            metadata,
            new ArrayList<>());
    FlussoRendicontazione mockFlusso = mock(FlussoRendicontazione.class);
    when(mockFDR1XmlParser.parseXmlStream(any(InputStream.class))).thenReturn(mockFlusso);

    try (MockedStatic<CommonUtil> mockedUtil = mockStatic(CommonUtil.class)) {
      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendFlowEvent", true))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendPaymentEvent", true))
          .thenReturn(true);
      mockedUtil
          .when(
              () ->
                  CommonUtil.getBlobFilesInDateRange(
                      anyString(),
                      anyString(),
                      anyString(),
                      any(LocalDate.class),
                      any(LocalDate.class),
                      any(Logger.class)))
          .thenReturn(Arrays.asList(mockBlobFileData));
      mockedUtil.when(() -> CommonUtil.validateBlobMetadata(any())).thenReturn(true);
      mockedUtil
          .when(
              () ->
                  CommonUtil.processXmlBlobAndSendToEventHub(
                      any(), any(), any(), any(), anyBoolean(), anyBoolean()))
          .thenReturn(false);
      mockedUtil
          .when(() -> CommonUtil.multiStatus(any(HttpRequestMessage.class), anyString()))
          .thenReturn(mockResponse);
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("container")))
          .thenReturn("fdr1-flows");
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("dateFrom")))
          .thenReturn("2025-04-02");
      mockedUtil
          .when(() -> CommonUtil.getJsonField(any(JsonNode.class), eq("dateTo")))
          .thenReturn("2025-04-05");

      mockedUtil
          .when(() -> CommonUtil.getBlobClient(
              "FDR_SA_CONNECTION_STRING",
              "fdr1-flows",
              "test.xml"))
          .thenReturn(mockBlobClient);

      HttpResponseMessage response = function.run(mockRequest, mockContext);

      assertEquals(HttpStatus.MULTI_STATUS, response.getStatus());

      InOrder inOrder = inOrder(blobTagService);

      inOrder.verify(blobTagService).updateTags(
          mockBlobClient,
          BlobTagService.BlobProcessingStatus.PROCESSING,
          "FDR1");

      inOrder.verify(blobTagService).updateTags(
          mockBlobClient,
          BlobTagService.BlobProcessingStatus.ERROR,
          "FDR1");

      inOrder.verifyNoMoreInteractions();

      mockedUtil.verify(
          () -> CommonUtil.getBlobClient(
              "FDR_SA_CONNECTION_STRING",
              "fdr1-flows",
              "test.xml"),
          times(2));
    }
  }

  @ParameterizedTest
  @CsvSource({
      "true, false",
      "false, true",
      "false, false"
  })
  void testPartialRecoveryDoesNotRemoveTags(
      boolean sendFlowEvent, boolean sendPaymentEvents) throws Exception {

    when(mockResponse.getStatus()).thenReturn(HttpStatus.OK);

    String requestBody =
        objectMapper.writeValueAsString(
            Map.of("fileName", "test.xml", "container", "fdr1-flows"));

    when(mockRequest.getBody()).thenReturn(Optional.of(requestBody));

    Map<String, String> metadata = new HashMap<>();
    metadata.put("key", "value");

    BlobFileData mockBlobFileData =
        new BlobFileData(
            "test.xml",
            SampleContentFileUtil.createGzipCompressedData(
                new byte[] {1, 2, 3}.toString()),
            metadata,
            new ArrayList<>());

    FlussoRendicontazione mockFlusso =
        mock(FlussoRendicontazione.class);

    when(mockFDR1XmlParser.parseXmlStream(any(InputStream.class)))
        .thenReturn(mockFlusso);

    try (MockedStatic<CommonUtil> mockedUtil = mockStatic(CommonUtil.class)) {

      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendFlowEvent", true))
          .thenReturn(sendFlowEvent);

      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendPaymentEvent", true))
          .thenReturn(sendPaymentEvents);

      mockedUtil
          .when(() -> CommonUtil.getBlobFile(
              anyString(), anyString(), anyString(), any()))
          .thenReturn(mockBlobFileData);

      mockedUtil
          .when(() -> CommonUtil.validateBlobMetadata(any()))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.processXmlBlobAndSendToEventHub(
              any(), any(), any(), any(),
              eq(sendFlowEvent), eq(sendPaymentEvents)))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.ok(
              any(HttpRequestMessage.class), anyString()))
          .thenReturn(mockResponse);

      mockedUtil
          .when(() -> CommonUtil.getJsonField(
              any(JsonNode.class), eq("fileName")))
          .thenReturn("test.xml");

      mockedUtil
          .when(() -> CommonUtil.getJsonField(
              any(JsonNode.class), eq("container")))
          .thenReturn("fdr1-flows");

      HttpResponseMessage response =
          function.run(mockRequest, mockContext);

      assertEquals(HttpStatus.OK, response.getStatus());

      mockedUtil.verify(
          () -> CommonUtil.processXmlBlobAndSendToEventHub(
              any(), any(), any(), any(),
              eq(sendFlowEvent), eq(sendPaymentEvents)));

      verifyNoInteractions(blobTagService);

      mockedUtil.verify(
          () -> CommonUtil.getBlobClient(
              anyString(), anyString(), anyString()),
          never());
    }
  }

  @Test
  void testMassiveRecoveryWithMixedResults() throws Exception {

    when(mockResponse.getStatus()).thenReturn(HttpStatus.MULTI_STATUS);

    String requestBody =
        objectMapper.writeValueAsString(
            Map.of(
                "dateFrom", "2025-04-02",
                "dateTo", "2025-04-05",
                "container", "fdr1-flows"));

    when(mockRequest.getBody()).thenReturn(Optional.of(requestBody));

    Map<String, String> metadata = new HashMap<>();
    metadata.put("key", "value");

    BlobFileData successBlob =
        new BlobFileData(
            "test-success.xml",
            SampleContentFileUtil.createGzipCompressedData("success"),
            metadata,
            new ArrayList<>());

    BlobFileData failedBlob =
        new BlobFileData(
            "test-failure.xml",
            SampleContentFileUtil.createGzipCompressedData("failure"),
            metadata,
            new ArrayList<>());

    FlussoRendicontazione successFlusso =
        mock(FlussoRendicontazione.class);

    FlussoRendicontazione failedFlusso =
        mock(FlussoRendicontazione.class);

    when(mockFDR1XmlParser.parseXmlStream(any(InputStream.class)))
        .thenReturn(successFlusso, failedFlusso);

    try (MockedStatic<CommonUtil> mockedUtil = mockStatic(CommonUtil.class)) {

      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendFlowEvent", true))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendPaymentEvent", true))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.getBlobFilesInDateRange(
              anyString(),
              anyString(),
              anyString(),
              any(LocalDate.class),
              any(LocalDate.class),
              any(Logger.class)))
          .thenReturn(Arrays.asList(successBlob, failedBlob));

      mockedUtil
          .when(() -> CommonUtil.validateBlobMetadata(any()))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.processXmlBlobAndSendToEventHub(
              any(), any(), eq(successFlusso), any(),
              eq(true), eq(true)))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.processXmlBlobAndSendToEventHub(
              any(), any(), eq(failedFlusso), any(),
              eq(true), eq(true)))
          .thenReturn(false);

      mockedUtil
          .when(() -> CommonUtil.getJsonField(
              any(JsonNode.class), eq("container")))
          .thenReturn("fdr1-flows");

      mockedUtil
          .when(() -> CommonUtil.getJsonField(
              any(JsonNode.class), eq("dateFrom")))
          .thenReturn("2025-04-02");

      mockedUtil
          .when(() -> CommonUtil.getJsonField(
              any(JsonNode.class), eq("dateTo")))
          .thenReturn("2025-04-05");

      mockedUtil
          .when(() -> CommonUtil.getBlobClient(
              "FDR_SA_CONNECTION_STRING",
              "fdr1-flows",
              "test-success.xml"))
          .thenReturn(mockBlobClient);

      mockedUtil
          .when(() -> CommonUtil.multiStatus(
              any(HttpRequestMessage.class), anyString()))
          .thenReturn(mockResponse);

      BlobClient failedBlobClient = mock(BlobClient.class);

      mockedUtil
          .when(() -> CommonUtil.getBlobClient(
              "FDR_SA_CONNECTION_STRING",
              "fdr1-flows",
              "test-failure.xml"))
          .thenReturn(failedBlobClient);

      HttpResponseMessage response =
          function.run(mockRequest, mockContext);

      assertEquals(HttpStatus.MULTI_STATUS, response.getStatus());

      mockedUtil.verify(
          () -> CommonUtil.processXmlBlobAndSendToEventHub(
              any(), any(), eq(successFlusso), any(),
              eq(true), eq(true)));

      mockedUtil.verify(
          () -> CommonUtil.processXmlBlobAndSendToEventHub(
              any(), any(), eq(failedFlusso), any(),
              eq(true), eq(true)));

      InOrder inOrder = inOrder(blobTagService);

      inOrder.verify(blobTagService).updateTags(
          mockBlobClient,
          BlobTagService.BlobProcessingStatus.PROCESSING,
          "FDR1");

      inOrder.verify(blobTagService).removeBlobProcessingTags(
          mockBlobClient,
          "FDR1");

      inOrder.verify(blobTagService).updateTags(
          failedBlobClient,
          BlobTagService.BlobProcessingStatus.PROCESSING,
          "FDR1");

      inOrder.verify(blobTagService).updateTags(
          failedBlobClient,
          BlobTagService.BlobProcessingStatus.ERROR,
          "FDR1");

      inOrder.verifyNoMoreInteractions();
    }
  }

  @Test
  void testCleanupFailureDoesNotAffectRecoveryResult() throws Exception {

    when(mockResponse.getStatus()).thenReturn(HttpStatus.OK);

    String requestBody =
        objectMapper.writeValueAsString(
            Map.of("fileName", "test.xml", "container", "fdr1-flows"));

    when(mockRequest.getBody()).thenReturn(Optional.of(requestBody));

    Map<String, String> metadata = new HashMap<>();
    metadata.put("key", "value");

    BlobFileData mockBlobFileData =
        new BlobFileData(
            "test.xml",
            SampleContentFileUtil.createGzipCompressedData("test"),
            metadata,
            new ArrayList<>());

    FlussoRendicontazione mockFlusso =
        mock(FlussoRendicontazione.class);

    when(mockFDR1XmlParser.parseXmlStream(any(InputStream.class)))
        .thenReturn(mockFlusso);

    try (MockedStatic<CommonUtil> mockedUtil = mockStatic(CommonUtil.class)) {

      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendFlowEvent", true))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.getBooleanQueryParam(
              mockRequest, "sendPaymentEvent", true))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.getBlobFile(
              anyString(), anyString(), anyString(), any()))
          .thenReturn(mockBlobFileData);

      mockedUtil
          .when(() -> CommonUtil.validateBlobMetadata(any()))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.processXmlBlobAndSendToEventHub(
              any(), any(), any(), any(), eq(true), eq(true)))
          .thenReturn(true);

      mockedUtil
          .when(() -> CommonUtil.getJsonField(
              any(JsonNode.class), eq("fileName")))
          .thenReturn("test.xml");

      mockedUtil
          .when(() -> CommonUtil.getJsonField(
              any(JsonNode.class), eq("container")))
          .thenReturn("fdr1-flows");

      mockedUtil
          .when(() -> CommonUtil.getBlobClient(
              "FDR_SA_CONNECTION_STRING",
              "fdr1-flows",
              "test.xml"))
          .thenThrow(new RuntimeException("Blob client unavailable"));

      mockedUtil
          .when(() -> CommonUtil.ok(
              any(HttpRequestMessage.class), anyString()))
          .thenReturn(mockResponse);


      HttpResponseMessage response =
          function.run(mockRequest, mockContext);

      assertEquals(HttpStatus.OK, response.getStatus());

      mockedUtil.verify(
          () -> CommonUtil.processXmlBlobAndSendToEventHub(
              any(), any(), any(), any(), eq(true), eq(true)));

      mockedUtil.verify(
          () -> CommonUtil.getBlobClient(
              "FDR_SA_CONNECTION_STRING",
              "fdr1-flows",
              "test.xml"),
          times(2));

      verifyNoInteractions(blobTagService);
    }
  }
}
