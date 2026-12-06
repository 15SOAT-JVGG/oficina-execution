package br.com.fiap.execution.adapter.out;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import java.net.URI;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;

@ApplicationScoped
public class ExecutionEventClients {
  @Produces
  @ApplicationScoped
  SnsClient snsClient(
      @ConfigProperty(name = "execution.events.region") String region,
      @ConfigProperty(name = "execution.events.sns-endpoint") Optional<String> endpoint,
      @ConfigProperty(name = "execution.aws.access-key-id") Optional<String> accessKey,
      @ConfigProperty(name = "execution.aws.secret-access-key") Optional<String> secretKey) {
    var builder = SnsClient.builder().region(Region.of(region));
    builder.credentialsProvider(credentials(accessKey, secretKey));
    endpoint.filter(value -> !value.isBlank()).ifPresent(value -> builder.endpointOverride(URI.create(value)));
    return builder.build();
  }

  @Produces
  @ApplicationScoped
  SqsClient sqsClient(
      @ConfigProperty(name = "execution.events.region") String region,
      @ConfigProperty(name = "execution.events.sqs-endpoint") Optional<String> endpoint,
      @ConfigProperty(name = "execution.aws.access-key-id") Optional<String> accessKey,
      @ConfigProperty(name = "execution.aws.secret-access-key") Optional<String> secretKey) {
    var builder = SqsClient.builder().region(Region.of(region));
    builder.credentialsProvider(credentials(accessKey, secretKey));
    endpoint.filter(value -> !value.isBlank()).ifPresent(value -> builder.endpointOverride(URI.create(value)));
    return builder.build();
  }

  private software.amazon.awssdk.auth.credentials.AwsCredentialsProvider credentials(
      Optional<String> accessKey, Optional<String> secretKey) {
    if (accessKey.isPresent() && secretKey.isPresent()) {
      return StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey.get(), secretKey.get()));
    }
    return DefaultCredentialsProvider.create();
  }
}
