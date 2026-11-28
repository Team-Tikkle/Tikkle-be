provider "aws" {
  region = "ap-northeast-2"

  default_tags {
    tags = {
      Project   = "tikkle"
      ManagedBy = "terraform"
      Stack     = "live"
    }
  }
}

# us-east-1에만 생기는 것: Route 53 헬스 체크 지표와 그 알람, 루트 계정 콘솔 로그인 이벤트.
provider "aws" {
  alias  = "us_east_1"
  region = "us-east-1"

  default_tags {
    tags = {
      Project   = "tikkle"
      ManagedBy = "terraform"
      Stack     = "live"
    }
  }
}
