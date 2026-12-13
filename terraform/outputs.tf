output "events_sns_topic_arn" {
  value = aws_sns_topic.events.arn
}

output "events_sqs_queue_url" {
  value = aws_sqs_queue.events.url
}

output "events_sqs_queue_arn" {
  value = aws_sqs_queue.events.arn
}

output "events_sqs_dlq_url" {
  value = aws_sqs_queue.events_dlq.url
}
