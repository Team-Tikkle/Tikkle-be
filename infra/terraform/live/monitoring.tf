# 운영 관측: 로그 모으기, 알람, 알림.
# - 알림은 SNS → 이메일(예산 알림과 같은 주소). 구독은 받는 사람이 확인 메일의 링크를 눌러야 시작된다.
# - 앱·Redis 컨테이너 로그는 compose 의 awslogs 드라이버가 /tikkle/app 으로 보낸다(앱 PR). 그룹은 여기서 만든다.
# - 로그 줄을 세는 메트릭 필터 → 알람. 앱 로그 형식은 Spring Boot 기본 콘솔 형식
#   "날짜  레벨 PID --- [스레드] 로거 : 메시지" 이고 컨테이너에서 java 가 PID 1 이다(Dockerfile 의 exec 형식 ENTRYPOINT).
# - us-east-1 에만 생기는 것(Route 53 헬스 체크 지표, 루트 콘솔 로그인 이벤트)은 그쪽 토픽으로 보낸다.

locals {
  app_log_group_name = "/tikkle/app"
  metric_namespace   = "Tikkle/App"

  # 알람 메일 본문에 들어가는 설명 앞머리
  alarm_prefix = "[티끌 운영]"
}

# ── 알림 ─────────────────────────────────────────────────────────────

resource "aws_sns_topic" "alerts" {
  name = "tikkle-alerts"
}

resource "aws_sns_topic_policy" "alerts" {
  arn    = aws_sns_topic.alerts.arn
  policy = data.aws_iam_policy_document.alerts_topic.json
}

data "aws_iam_policy_document" "alerts_topic" {
  statement {
    sid     = "AccountOwner"
    actions = ["SNS:GetTopicAttributes", "SNS:SetTopicAttributes", "SNS:Subscribe", "SNS:ListSubscriptionsByTopic", "SNS:Publish"]
    principals {
      type        = "AWS"
      identifiers = ["arn:aws:iam::${local.account_id}:root"]
    }
    resources = [aws_sns_topic.alerts.arn]
  }

  statement {
    sid     = "CloudWatchAlarms"
    actions = ["SNS:Publish"]
    principals {
      type        = "Service"
      identifiers = ["cloudwatch.amazonaws.com"]
    }
    resources = [aws_sns_topic.alerts.arn]
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
  }
}

resource "aws_sns_topic_subscription" "alerts_email" {
  for_each  = toset(var.budget_emails)
  topic_arn = aws_sns_topic.alerts.arn
  protocol  = "email"
  endpoint  = each.value
}

resource "aws_sns_topic" "alerts_global" {
  provider = aws.us_east_1
  name     = "tikkle-alerts-global"
}

resource "aws_sns_topic_policy" "alerts_global" {
  provider = aws.us_east_1
  arn      = aws_sns_topic.alerts_global.arn
  policy   = data.aws_iam_policy_document.alerts_global_topic.json
}

data "aws_iam_policy_document" "alerts_global_topic" {
  statement {
    sid     = "AccountOwner"
    actions = ["SNS:GetTopicAttributes", "SNS:SetTopicAttributes", "SNS:Subscribe", "SNS:ListSubscriptionsByTopic", "SNS:Publish"]
    principals {
      type        = "AWS"
      identifiers = ["arn:aws:iam::${local.account_id}:root"]
    }
    resources = [aws_sns_topic.alerts_global.arn]
  }

  statement {
    sid     = "CloudWatchAlarms"
    actions = ["SNS:Publish"]
    principals {
      type        = "Service"
      identifiers = ["cloudwatch.amazonaws.com"]
    }
    resources = [aws_sns_topic.alerts_global.arn]
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
  }

  statement {
    sid     = "RootSignInRule"
    actions = ["SNS:Publish"]
    principals {
      type        = "Service"
      identifiers = ["events.amazonaws.com"]
    }
    resources = [aws_sns_topic.alerts_global.arn]
    condition {
      test     = "ArnEquals"
      variable = "aws:SourceArn"
      values   = [aws_cloudwatch_event_rule.root_sign_in.arn]
    }
  }
}

resource "aws_sns_topic_subscription" "alerts_global_email" {
  provider  = aws.us_east_1
  for_each  = toset(var.budget_emails)
  topic_arn = aws_sns_topic.alerts_global.arn
  protocol  = "email"
  endpoint  = each.value
}

# ── 앱 로그 ───────────────────────────────────────────────────────────

resource "aws_cloudwatch_log_group" "app" {
  name              = local.app_log_group_name
  retention_in_days = 30
}

# 로그 줄을 세는 필터. 맞는 줄이 없어도 로그가 들어오면 0을 남겨 지표가 끊기지 않게 한다.
locals {
  log_metric_filters = {
    app_errors = {
      metric  = "AppErrorLines"
      pattern = "\"ERROR 1 ---\""
    }
    sms_send_failed = {
      metric  = "SmsSendFailed"
      pattern = "\"ERROR 1 ---\" \"[SmsService]\""
    }
    deposit_poller_heartbeat = {
      metric  = "DepositPollerHeartbeat"
      pattern = "\"[PollerHeartbeat]\" \"deposit=ok\""
    }
    trade_poller_heartbeat = {
      metric  = "TradePollerHeartbeat"
      pattern = "\"[PollerHeartbeat]\" \"trade=ok\""
    }
  }
}

resource "aws_cloudwatch_log_metric_filter" "app" {
  for_each       = local.log_metric_filters
  name           = "tikkle-${replace(each.key, "_", "-")}"
  log_group_name = aws_cloudwatch_log_group.app.name
  pattern        = each.value.pattern

  metric_transformation {
    name          = each.value.metric
    namespace     = local.metric_namespace
    value         = "1"
    default_value = "0"
  }
}

# ── 로그 경보 ─────────────────────────────────────────────────────────
# 메일은 바로 봐야 할 때만 보낸다: 오류가 이어지거나 쌓일 때. 요청 하나가 남긴 오류 몇 줄로는 울리지 않는다.

resource "aws_cloudwatch_metric_alarm" "app_errors" {
  alarm_name          = "tikkle-app-errors"
  alarm_description   = "${local.alarm_prefix} 앱 ERROR 로그가 이어진다(5분 창 3개 중 2개에서 5줄 이상). /tikkle/app 로그를 본다"
  namespace           = local.metric_namespace
  metric_name         = aws_cloudwatch_log_metric_filter.app["app_errors"].metric_transformation[0].name
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 3
  datapoints_to_alarm = 2
  threshold           = 5
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alerts.arn]
  ok_actions          = [aws_sns_topic.alerts.arn]
}

resource "aws_cloudwatch_metric_alarm" "sms_send_failed" {
  alarm_name          = "tikkle-sms-send-failed"
  alarm_description   = "${local.alarm_prefix} 인증문자 발송 실패가 15분에 3건 이상. CoolSMS API 키의 허용 IP·발신번호·잔액을 본다"
  namespace           = local.metric_namespace
  metric_name         = aws_cloudwatch_log_metric_filter.app["sms_send_failed"].metric_transformation[0].name
  statistic           = "Sum"
  period              = 900
  evaluation_periods  = 1
  threshold           = 3
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alerts.arn]
  ok_actions          = [aws_sns_topic.alerts.arn]
}

# 하트비트: 5분 동안 정상 줄이 하나도 없으면 경보. 로그가 아예 안 들어와도(앱이 죽음) 경보다.
resource "aws_cloudwatch_metric_alarm" "poller_heartbeat" {
  for_each = {
    deposit = { filter = "deposit_poller_heartbeat", label = "입금" }
    trade   = { filter = "trade_poller_heartbeat", label = "체결" }
  }

  alarm_name          = "tikkle-${each.key}-poller-heartbeat"
  alarm_description   = "${local.alarm_prefix} ${each.value.label} 폴러가 5분 동안 돌지 않았다. 앱이 죽었거나 스케줄러가 막혔다 — 진행 중인 결제 건이 멈춰 있을 수 있다"
  namespace           = local.metric_namespace
  metric_name         = aws_cloudwatch_log_metric_filter.app[each.value.filter].metric_transformation[0].name
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 1
  comparison_operator = "LessThanThreshold"
  treat_missing_data  = "breaching"
  actions_enabled     = var.heartbeat_and_healthz_alarms_enabled
  alarm_actions       = [aws_sns_topic.alerts.arn]
  ok_actions          = [aws_sns_topic.alerts.arn]
}

# ── 서버·DB 경보 (기본 지표) ──────────────────────────────────────────

resource "aws_cloudwatch_metric_alarm" "ec2_status_check" {
  alarm_name          = "tikkle-ec2-status-check"
  alarm_description   = "${local.alarm_prefix} API 서버 상태 검사 실패(2분). 하드웨어 문제면 자동 복구가 같은 IP로 다시 띄운다"
  namespace           = "AWS/EC2"
  metric_name         = "StatusCheckFailed"
  dimensions          = { InstanceId = aws_instance.api.id }
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 2
  threshold           = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "breaching"
  alarm_actions       = [aws_sns_topic.alerts.arn]
  ok_actions          = [aws_sns_topic.alerts.arn]
}

resource "aws_cloudwatch_metric_alarm" "ec2_cpu_high" {
  alarm_name          = "tikkle-ec2-cpu-high"
  alarm_description   = "${local.alarm_prefix} API 서버 CPU 평균 80% 초과 15분"
  namespace           = "AWS/EC2"
  metric_name         = "CPUUtilization"
  dimensions          = { InstanceId = aws_instance.api.id }
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 3
  threshold           = 80
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "missing"
  alarm_actions       = [aws_sns_topic.alerts.arn]
  ok_actions          = [aws_sns_topic.alerts.arn]
}

resource "aws_cloudwatch_metric_alarm" "rds_free_storage_low" {
  alarm_name          = "tikkle-rds-free-storage-low"
  alarm_description   = "${local.alarm_prefix} RDS 여유 저장 공간 2GiB 미만"
  namespace           = "AWS/RDS"
  metric_name         = "FreeStorageSpace"
  dimensions          = { DBInstanceIdentifier = aws_db_instance.main.identifier }
  statistic           = "Minimum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 2 * 1024 * 1024 * 1024
  comparison_operator = "LessThanThreshold"
  treat_missing_data  = "missing"
  alarm_actions       = [aws_sns_topic.alerts.arn]
  ok_actions          = [aws_sns_topic.alerts.arn]
}

resource "aws_cloudwatch_metric_alarm" "rds_cpu_high" {
  alarm_name          = "tikkle-rds-cpu-high"
  alarm_description   = "${local.alarm_prefix} RDS CPU 평균 80% 초과 15분"
  namespace           = "AWS/RDS"
  metric_name         = "CPUUtilization"
  dimensions          = { DBInstanceIdentifier = aws_db_instance.main.identifier }
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 3
  threshold           = 80
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "missing"
  alarm_actions       = [aws_sns_topic.alerts.arn]
  ok_actions          = [aws_sns_topic.alerts.arn]
}

# db.t4g.micro(1GiB). 2026-11-28 한가할 때 24시간 최소 132.8MiB — 기준 100MiB와 가까워 15분 연속일 때만 울린다.
resource "aws_cloudwatch_metric_alarm" "rds_freeable_memory_low" {
  alarm_name          = "tikkle-rds-freeable-memory-low"
  alarm_description   = "${local.alarm_prefix} RDS 여유 메모리 100MiB 미만 15분"
  namespace           = "AWS/RDS"
  metric_name         = "FreeableMemory"
  dimensions          = { DBInstanceIdentifier = aws_db_instance.main.identifier }
  statistic           = "Minimum"
  period              = 300
  evaluation_periods  = 3
  threshold           = 100 * 1024 * 1024
  comparison_operator = "LessThanThreshold"
  treat_missing_data  = "missing"
  alarm_actions       = [aws_sns_topic.alerts.arn]
  ok_actions          = [aws_sns_topic.alerts.arn]
}

# ── 밖에서 보는 확인 ──────────────────────────────────────────────────
# nginx 의 /healthz 가 서버 안 8081 헬스 응답({"status":"UP",...})만 넘긴다(앱 PR + 서버 nginx 반영).
# Route 53 은 인증서 유효성을 보지 않는다 — 인증서 만료는 GitHub Actions 가 따로 본다(앱 PR).
resource "aws_route53_health_check" "api" {
  fqdn              = aws_route53_record.api.name
  port              = 443
  type              = "HTTPS_STR_MATCH"
  resource_path     = "/healthz"
  search_string     = "\"UP\""
  enable_sni        = true
  request_interval  = 30
  failure_threshold = 3

  tags = {
    Name = "tikkle-api-healthz"
  }
}

resource "aws_cloudwatch_metric_alarm" "api_healthz" {
  provider            = aws.us_east_1
  alarm_name          = "tikkle-api-healthz"
  alarm_description   = "${local.alarm_prefix} 밖에서 https://api.tikkle.xyz/healthz 가 실패한다(nginx·앱·DNS·네트워크)"
  namespace           = "AWS/Route53"
  metric_name         = "HealthCheckStatus"
  dimensions          = { HealthCheckId = aws_route53_health_check.api.id }
  statistic           = "Minimum"
  period              = 60
  evaluation_periods  = 2
  threshold           = 1
  comparison_operator = "LessThanThreshold"
  treat_missing_data  = "breaching"
  actions_enabled     = var.heartbeat_and_healthz_alarms_enabled
  alarm_actions       = [aws_sns_topic.alerts_global.arn]
  ok_actions          = [aws_sns_topic.alerts_global.arn]
}

# ── 루트 계정 콘솔 로그인 ─────────────────────────────────────────────
# 콘솔 로그인 이벤트는 us-east-1 의 기본 이벤트 버스로 온다(CloudTrail 경유). 루트로 로그인하면 메일을 보낸다.
resource "aws_cloudwatch_event_rule" "root_sign_in" {
  provider    = aws.us_east_1
  name        = "tikkle-root-console-sign-in"
  description = "루트 계정 콘솔 로그인"
  event_pattern = jsonencode({
    "detail-type" = ["AWS Console Sign In via CloudTrail"]
    detail = {
      userIdentity = { type = ["Root"] }
    }
  })
}

resource "aws_cloudwatch_event_target" "root_sign_in" {
  provider = aws.us_east_1
  rule     = aws_cloudwatch_event_rule.root_sign_in.name
  arn      = aws_sns_topic.alerts_global.arn

  input_transformer {
    input_paths = {
      time   = "$.time"
      ip     = "$.detail.sourceIPAddress"
      result = "$.detail.responseElements.ConsoleLogin"
    }
    input_template = "\"${local.alarm_prefix} 루트 계정 콘솔 로그인 - 시각 <time>, IP <ip>, 결과 <result>. 본인이 아니면 루트 비밀번호·MFA 를 바로 확인한다\""
  }
}
