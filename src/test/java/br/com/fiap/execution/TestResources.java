package br.com.fiap.execution;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.util.Base64;
import java.util.Map;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.ResourceInUseException;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.KeyType;

public class TestResources implements QuarkusTestResourceLifecycleManager {
  static PrivateKey privateKey;
  static String endpoint;
  private GenericContainer<?> localStack;

  @Override
  public Map<String, String> start() {
    try {
      var generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      var pair = generator.generateKeyPair();
      privateKey = pair.getPrivate();
      Path publicKey = Files.createTempFile("execution-public-", ".pem");
      Files.writeString(publicKey, "-----BEGIN PUBLIC KEY-----\n"
          + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(pair.getPublic().getEncoded())
          + "\n-----END PUBLIC KEY-----\n");
      publicKey.toFile().deleteOnExit();

      localStack = new GenericContainer<>(DockerImageName.parse("localstack/localstack:3.8"))
          .withEnv("SERVICES", "dynamodb,sns,sqs")
          .withEnv("AWS_DEFAULT_REGION", "us-east-1")
          .withEnv("SQS_ENDPOINT_STRATEGY", "path")
          .withExposedPorts(4566);
      localStack.start();
      endpoint = "http://" + localStack.getHost() + ":" + localStack.getMappedPort(4566);
      try (var db = DynamoDbClient.builder().endpointOverride(URI.create(endpoint))
          .region(Region.US_EAST_1)
          .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
          .build()) {
        createTable(db, "execution-test-stock", "partId");
        createTable(db, "execution-test-reservations", "reservationId");
        createTable(db, "execution-test-outbox", "eventId");
        createTable(db, "execution-test-execution-inbox", "eventId");
      }
      createTopicsAndQueues(endpoint);
      return Map.ofEntries(
          Map.entry("mp.jwt.verify.publickey.location", publicKey.toUri().toString()),
          Map.entry("execution.dynamo.endpoint", endpoint),
          Map.entry("execution.dynamo.table", "execution-test-stock"),
          Map.entry("execution.dynamo.reservations-table", "execution-test-reservations"),
          Map.entry("execution.dynamo.inbox-table", "execution-test-execution-inbox"),
          Map.entry("execution.dynamo.outbox-table", "execution-test-outbox"),
          Map.entry("execution.events.region", "us-east-1"),
          Map.entry("execution.dynamo.region", "us-east-1"),
          Map.entry("execution.events.sqs-queue-url", queueUrl(endpoint, "execution-events.fifo")),
          Map.entry("execution.events.sqs-endpoint", endpoint),
          Map.entry("execution.events.sns-topic-arn", "arn:aws:sns:us-east-1:000000000000:execution-events.fifo"),
          Map.entry("execution.events.sns-endpoint", endpoint),
          Map.entry("execution.test.output-queue-url", queueUrl(endpoint, "assert-events.fifo")),
          Map.entry("execution.test.os-topic-arn", "arn:aws:sns:us-east-1:000000000000:os-events.fifo"),
          Map.entry("execution.test.billing-topic-arn", "arn:aws:sns:us-east-1:000000000000:billing-events.fifo"),
          Map.entry("execution.aws.access-key-id", "local"),
          Map.entry("execution.aws.secret-access-key", "local"),
          Map.entry("execution.events.poll-interval", "PT1S"),
          Map.entry("execution.events.outbox-interval", "PT1S"));
    } catch (Exception exception) {
      throw new RuntimeException(exception);
    }
  }

  private void createTable(DynamoDbClient db, String table, String key) {
    try {
      db.createTable(r -> r.tableName(table)
          .attributeDefinitions(a -> a.attributeName(key).attributeType(ScalarAttributeType.S))
          .keySchema(k -> k.attributeName(key).keyType(KeyType.HASH))
          .billingMode(BillingMode.PAY_PER_REQUEST));
    } catch (ResourceInUseException ignored) {
      // Quarkus can recreate the test resource between test classes.
    }
    db.waiter().waitUntilTableExists(r -> r.tableName(table));
  }

  private void createTopicsAndQueues(String endpoint) {
    try (var sns = software.amazon.awssdk.services.sns.SnsClient.builder()
        .endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1)
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"))).build();
        var sqs = software.amazon.awssdk.services.sqs.SqsClient.builder()
            .endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"))).build()) {
      String osTopic = createTopic(sns, "os-events.fifo");
      String billingTopic = createTopic(sns, "billing-events.fifo");
      String executionTopic = createTopic(sns, "execution-events.fifo");
      String executionDlq = createQueue(sqs, "execution-events-dlq.fifo");
      String executionDlqArn = queueArn(sqs, executionDlq);
      String executionQueue = createQueue(sqs, "execution-events.fifo", Map.of(
          software.amazon.awssdk.services.sqs.model.QueueAttributeName.FIFO_QUEUE, "true",
          software.amazon.awssdk.services.sqs.model.QueueAttributeName.REDRIVE_POLICY,
          "{\"deadLetterTargetArn\":\"" + executionDlqArn + "\",\"maxReceiveCount\":\"5\"}"));
      String responseQueue = createQueue(sqs, "assert-events.fifo");
      subscribe(sns, sqs, osTopic, executionQueue,
          "{\"type\":[\"work-order.estimate-submission-requested\"]}");
      subscribe(sns, sqs, billingTopic, executionQueue,
          "{\"type\":[\"part.created\",\"estimate.approved\",\"estimate.rejected\",\"estimate.expired\"]}");
      subscribe(sns, sqs, executionTopic, responseQueue,
          "{\"type\":[\"parts.reserved\",\"parts.reservation-failed\",\"parts.released\",\"execution.enqueued\",\"execution.completed\",\"execution.failed\"]}");
    }
  }

  private String createTopic(software.amazon.awssdk.services.sns.SnsClient sns, String name) {
    return sns.createTopic(r -> r.name(name)
        .attributes(Map.of("FifoTopic", "true", "ContentBasedDeduplication", "false"))).topicArn();
  }

  private String createQueue(software.amazon.awssdk.services.sqs.SqsClient sqs, String name) {
    return createQueue(sqs, name,
        Map.of(software.amazon.awssdk.services.sqs.model.QueueAttributeName.FIFO_QUEUE, "true"));
  }

  private String createQueue(software.amazon.awssdk.services.sqs.SqsClient sqs, String name,
      Map<software.amazon.awssdk.services.sqs.model.QueueAttributeName, String> attributes) {
    String url = sqs.createQueue(r -> r.queueName(name).attributes(attributes)).queueUrl();
    String arn = queueArn(sqs, url);
    String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
        + "\"Principal\":\"*\",\"Action\":\"sqs:SendMessage\",\"Resource\":\"" + arn
        + "\",\"Condition\":{\"ArnLike\":{\"aws:SourceArn\":\"arn:aws:sns:us-east-1:000000000000:*\"}}}]}";
    sqs.setQueueAttributes(r -> r.queueUrl(url).attributes(Map.of(
        software.amazon.awssdk.services.sqs.model.QueueAttributeName.POLICY, policy)));
    return url;
  }

  private String queueArn(software.amazon.awssdk.services.sqs.SqsClient sqs, String url) {
    return sqs.getQueueAttributes(r -> r.queueUrl(url)
        .attributeNames(software.amazon.awssdk.services.sqs.model.QueueAttributeName.QUEUE_ARN))
        .attributes().get(software.amazon.awssdk.services.sqs.model.QueueAttributeName.QUEUE_ARN);
  }

  private void subscribe(software.amazon.awssdk.services.sns.SnsClient sns,
      software.amazon.awssdk.services.sqs.SqsClient sqs, String topic, String queue, String filter) {
    sns.subscribe(r -> r.topicArn(topic).protocol("sqs").endpoint(queueArn(sqs, queue))
        .attributes(Map.of("RawMessageDelivery", "true", "FilterPolicy", filter)));
  }

  private String queueUrl(String endpoint, String name) {
    return endpoint + "/queue/us-east-1/000000000000/" + name;
  }

  @Override
  public void stop() {
    if (localStack != null) {
      localStack.stop();
    }
  }
}
