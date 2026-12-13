locals {
  topic_name = "oficina-execution-events-${var.environment}.fifo"
  queue_name = "execution-events-${var.environment}.fifo"
  subscriptions = merge(
    var.os_topic_arn == "" ? {} : { os = {
      arn    = var.os_topic_arn
      filter = ["work-order.estimate-submission-requested"]
    } },
    var.billing_topic_arn == "" ? {} : { billing = {
      arn    = var.billing_topic_arn
      filter = ["part.created", "estimate.approved", "estimate.rejected", "estimate.expired"]
    } }
  )
}

data "aws_caller_identity" "current" {}
data "aws_partition" "current" {}

locals {
  events_queue_arn = "arn:${data.aws_partition.current.partition}:sqs:${var.aws_region}:${data.aws_caller_identity.current.account_id}:${local.queue_name}"
}

resource "aws_sns_topic" "events" {
  name                        = local.topic_name
  fifo_topic                  = true
  content_based_deduplication = false
}

resource "aws_sns_topic_policy" "events" {
  arn = aws_sns_topic.events.arn
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "DenyInsecureTransport"
      Effect    = "Deny"
      Principal = "*"
      Action    = "sns:Publish"
      Resource  = aws_sns_topic.events.arn
      Condition = { Bool = { "aws:SecureTransport" = "false" } }
    }]
  })
}

resource "aws_sqs_queue" "events_dlq" {
  name                        = replace(local.queue_name, ".fifo", "-dlq.fifo")
  fifo_queue                  = true
  content_based_deduplication = false
  message_retention_seconds   = 1209600
  sqs_managed_sse_enabled     = true
  fifo_throughput_limit       = "perQueue"
  redrive_allow_policy = jsonencode({
    redrivePermission = "byQueue"
    sourceQueueArns   = [local.events_queue_arn]
  })
}

resource "aws_sqs_queue" "events" {
  name                        = local.queue_name
  fifo_queue                  = true
  content_based_deduplication = false
  message_retention_seconds   = 345600
  receive_wait_time_seconds   = 20
  visibility_timeout_seconds  = 120
  sqs_managed_sse_enabled     = true
  fifo_throughput_limit       = "perQueue"
  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.events_dlq.arn
    maxReceiveCount     = 5
  })
}

resource "aws_sqs_queue_policy" "events" {
  for_each  = length(local.subscriptions) == 0 ? {} : { events = true }
  queue_url = aws_sqs_queue.events.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "AllowTopicSubscriptions"
      Effect    = "Allow"
      Principal = { Service = "sns.amazonaws.com" }
      Action    = "sqs:SendMessage"
      Resource  = aws_sqs_queue.events.arn
      Condition = {
        ArnEquals    = { "aws:SourceArn" = [for subscription in local.subscriptions : subscription.arn] }
        StringEquals = { "aws:SourceAccount" = data.aws_caller_identity.current.account_id }
      }
    }]
  })
}

resource "aws_sns_topic_subscription" "events" {
  for_each             = local.subscriptions
  topic_arn            = each.value.arn
  protocol             = "sqs"
  endpoint             = aws_sqs_queue.events.arn
  raw_message_delivery = true
  filter_policy_scope  = "MessageBody"
  filter_policy        = jsonencode({ type = each.value.filter })
  depends_on           = [aws_sqs_queue_policy.events]
}

resource "aws_cloudwatch_metric_alarm" "events_dlq" {
  alarm_name          = "${local.queue_name}-dlq-nonempty"
  alarm_description   = "A DLQ contém eventos que precisam de análise antes de redrive."
  namespace           = "AWS/SQS"
  metric_name         = "ApproximateNumberOfMessagesVisible"
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  dimensions          = { QueueName = aws_sqs_queue.events_dlq.name }
}

resource "aws_cloudwatch_metric_alarm" "events_age" {
  alarm_name          = "${local.queue_name}-oldest-message-age"
  alarm_description   = "A idade do evento mais antigo ultrapassou cinco minutos."
  namespace           = "AWS/SQS"
  metric_name         = "ApproximateAgeOfOldestMessage"
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 5
  threshold           = 300
  comparison_operator = "GreaterThanThreshold"
  dimensions          = { QueueName = aws_sqs_queue.events.name }
}
