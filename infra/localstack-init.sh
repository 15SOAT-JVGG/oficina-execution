#!/bin/sh
set -eu

create_table() {
  name="$1"
  key="$2"
  awslocal dynamodb describe-table --table-name "$name" >/dev/null 2>&1 || \
    awslocal dynamodb create-table --table-name "$name" \
      --attribute-definitions "AttributeName=$key,AttributeType=S" \
      --key-schema "AttributeName=$key,KeyType=HASH" \
      --billing-mode PAY_PER_REQUEST >/dev/null
}

create_table oficina-execution-stock-homolog partId
create_table oficina-execution-reservations reservationId
create_table oficina-execution-inbox eventId
create_table oficina-execution-outbox eventId

create_topic() {
  awslocal sns create-topic --name "$1" \
    --attributes FifoTopic=true,ContentBasedDeduplication=false --query TopicArn --output text
}

os_topic=$(create_topic os-events.fifo)
billing_topic=$(create_topic billing-events.fifo)
execution_topic=$(create_topic execution-events.fifo)
execution_dlq=$(awslocal sqs create-queue --queue-name execution-events-dlq.fifo \
  --attributes FifoQueue=true --query QueueUrl --output text)
execution_dlq_arn=$(awslocal sqs get-queue-attributes --queue-url "$execution_dlq" \
  --attribute-names QueueArn --query Attributes.QueueArn --output text)
export execution_dlq_arn
execution_queue_attributes=$(python3 -c 'import json,os; print(json.dumps({"FifoQueue":"true","RedrivePolicy":json.dumps({"deadLetterTargetArn":os.environ["execution_dlq_arn"],"maxReceiveCount":"5"})}))')
execution_queue=$(awslocal sqs create-queue --queue-name execution-events.fifo \
  --attributes "$execution_queue_attributes" --query QueueUrl --output text)
response_queue=$(awslocal sqs create-queue --queue-name execution-response-test.fifo \
  --attributes FifoQueue=true --query QueueUrl --output text)
execution_queue_arn=$(awslocal sqs get-queue-attributes --queue-url "$execution_queue" \
  --attribute-names QueueArn --query Attributes.QueueArn --output text)
response_queue_arn=$(awslocal sqs get-queue-attributes --queue-url "$response_queue" \
  --attribute-names QueueArn --query Attributes.QueueArn --output text)
export execution_queue_arn response_queue_arn os_topic billing_topic execution_topic
policy=$(python3 -c 'import json,os; print(json.dumps({"Policy":json.dumps({"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"sns.amazonaws.com"},"Action":"sqs:SendMessage","Resource":os.environ["execution_queue_arn"],"Condition":{"ArnLike":{"aws:SourceArn":"arn:aws:sns:us-east-1:000000000000:*"}}}]})}))')
response_policy=$(python3 -c 'import json,os; print(json.dumps({"Policy":json.dumps({"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"sns.amazonaws.com"},"Action":"sqs:SendMessage","Resource":os.environ["response_queue_arn"],"Condition":{"ArnEquals":{"aws:SourceArn":os.environ["execution_topic"]}}}]})}))')
awslocal sqs set-queue-attributes --queue-url "$execution_queue" --attributes "$policy"
awslocal sqs set-queue-attributes --queue-url "$response_queue" --attributes "$response_policy"
awslocal sns subscribe --topic-arn "$os_topic" --protocol sqs --notification-endpoint "$execution_queue_arn" \
  --attributes '{"RawMessageDelivery":"true","FilterPolicy":"{\"type\":[\"work-order.estimate-submission-requested\"]}"}' >/dev/null
awslocal sns subscribe --topic-arn "$billing_topic" --protocol sqs --notification-endpoint "$execution_queue_arn" \
  --attributes '{"RawMessageDelivery":"true","FilterPolicy":"{\"type\":[\"part.created\",\"estimate.approved\",\"estimate.rejected\",\"estimate.expired\"]}"}' >/dev/null
awslocal sns subscribe --topic-arn "$execution_topic" --protocol sqs --notification-endpoint "$response_queue_arn" \
  --attributes '{"RawMessageDelivery":"true","FilterPolicy":"{\"type\":[\"parts.reserved\",\"parts.reservation-failed\",\"parts.released\",\"execution.enqueued\",\"execution.completed\"]}"}' >/dev/null
touch /tmp/execution-localstack-ready
