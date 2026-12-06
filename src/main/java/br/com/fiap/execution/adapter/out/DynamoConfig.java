package br.com.fiap.execution.adapter.out;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import java.net.URI;
import java.util.Optional;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

@ApplicationScoped
public class DynamoConfig {
  @Produces
  @ApplicationScoped
  DynamoDbClient client(
      @ConfigProperty(name = "execution.dynamo.region") String region,
      @ConfigProperty(name = "execution.dynamo.endpoint") String endpoint,
      @ConfigProperty(name = "execution.aws.access-key-id") Optional<String> accessKey,
      @ConfigProperty(name = "execution.aws.secret-access-key") Optional<String> secretKey) {
    var builder = DynamoDbClient.builder()
        .region(Region.of(region));
    if (accessKey.isPresent() && secretKey.isPresent()) {
      builder.credentialsProvider(StaticCredentialsProvider.create(
          AwsBasicCredentials.create(accessKey.get(), secretKey.get())));
    } else {
      builder.credentialsProvider(DefaultCredentialsProvider.create());
    }
    if (!endpoint.isBlank()) builder.endpointOverride(URI.create(endpoint));
    return builder.build();
  }
}
