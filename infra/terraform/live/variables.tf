# 값은 live/terraform.tfvars 에 둔다 (gitignore). 틀은 terraform.tfvars.example.

variable "budget_limit_usd" {
  description = "월 예산(USD). 크레딧을 빼기 전 사용액 기준. 기본값은 크레딧 $1,000을 12개월로 나눈 값"
  type        = number
  default     = 85
}

variable "budget_emails" {
  description = "예산 알림과 운영 알람(SNS)을 받을 이메일 주소. 레포에는 적지 않는다"
  type        = list(string)

  validation {
    condition     = length(var.budget_emails) > 0
    error_message = "예산 알림을 받을 이메일을 하나 이상 넣어야 한다."
  }
}

variable "heartbeat_and_healthz_alarms_enabled" {
  description = "폴러 하트비트·밖에서 보는 헬스 알람이 메일을 보낼지. 신호(앱의 하트비트 줄, 서버 nginx의 /healthz)가 없을 때는 늘 경보 상태라 false로 끈다 — 새 서버를 처음 띄울 때 등"
  type        = bool
  default     = true
}
