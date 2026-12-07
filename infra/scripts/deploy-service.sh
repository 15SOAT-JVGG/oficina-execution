#!/usr/bin/env bash
set -euo pipefail

: "${NAMESPACE:?}" "${ECR_REPOSITORY_URL:?}" "${IMAGE_TAG:?}" "${JWT_PUBLIC_KEY_B64:?}"
service=oficina-execution
config_file="$(mktemp)"
jwt_file="$(mktemp)"
trap 'rm -f "$config_file" "$jwt_file"' EXIT
umask 077

write_config() { printf '%s=%s\n' "$1" "$2" >> "$config_file"; }
for key in AWS_REGION DYNAMODB_TABLE DYNAMODB_RESERVATIONS_TABLE DYNAMODB_INBOX_TABLE \
  DYNAMODB_OUTBOX_TABLE EXECUTION_EVENTS_SQS_QUEUE_URL EXECUTION_EVENTS_SNS_TOPIC_ARN JWT_ISSUER; do
  write_config "$key" "${!key:-}"
done
write_config JWT_PUBLIC_KEY_LOCATION file:/etc/jwt/publicKey.pem
write_config QUARKUS_MANAGEMENT_ENABLED true
write_config QUARKUS_MANAGEMENT_HOST 0.0.0.0
write_config QUARKUS_MANAGEMENT_PORT 9000
write_config QUARKUS_MANAGEMENT_ROOT_PATH /q
write_config OTEL_SDK_DISABLED false
write_config OTEL_EXPORTER_OTLP_ENDPOINT http://alloy.observability.svc.cluster.local:4317

for key in DYNAMODB_TABLE DYNAMODB_RESERVATIONS_TABLE DYNAMODB_INBOX_TABLE DYNAMODB_OUTBOX_TABLE \
  EXECUTION_EVENTS_SQS_QUEUE_URL EXECUTION_EVENTS_SNS_TOPIC_ARN JWT_ISSUER; do
  [[ -n "${!key:-}" ]] || { echo "Environment variable $key must be configured after infra issue #52." >&2; exit 1; }
done
printf '%s' "$JWT_PUBLIC_KEY_B64" | base64 --decode > "$jwt_file"
grep -q 'BEGIN PUBLIC KEY' "$jwt_file" || { echo 'JWT_PUBLIC_KEY_B64 is not a PEM public key.' >&2; exit 1; }

kubectl create configmap "$service-config" --namespace "$NAMESPACE" --from-env-file="$config_file" \
  --dry-run=client -o yaml | kubectl apply -f -
kubectl create secret generic "$service-jwt" --namespace "$NAMESPACE" --from-file=publicKey.pem="$jwt_file" \
  --dry-run=client -o yaml | kubectl apply -f -

overlay="$GITHUB_WORKSPACE/k8s/overlays/$NAMESPACE"
cd "$overlay"
deployed_image="$(kubectl get deployment "$service" --namespace "$NAMESPACE" \
  -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null || true)"
kustomize edit set image "$service=$ECR_REPOSITORY_URL:$IMAGE_TAG"
kubectl apply -k .
if [[ "$deployed_image" == "$ECR_REPOSITORY_URL:$IMAGE_TAG" ]]; then
  kubectl rollout restart "deployment/$service" --namespace "$NAMESPACE"
fi
kubectl rollout status "deployment/$service" --namespace "$NAMESPACE" --timeout=10m
hostname="$(kubectl get service "$service-gateway" --namespace "$NAMESPACE" \
  -o jsonpath='{.status.loadBalancer.ingress[0].hostname}')"
[[ -n "$hostname" ]] || { echo 'Internal NLB has no hostname after the service rollout.' >&2; exit 1; }
printf 'url=http://%s\n' "$hostname" >> "$GITHUB_OUTPUT"
