-- 연동 계정의 투자 활성 여부 기본값을 엔티티와 같게 TRUE로 둔다.
-- 앱은 이 값을 항상 넣으므로 동작은 바뀌지 않는다. 앱을 거치지 않고 넣는 행에도 TRUE가 들어가게 한다.
-- 기본값만 바꾸는 변경이라 테이블을 다시 쓰지 않는다.
ALTER TABLE linked_accounts ALTER COLUMN is_investment_enabled SET DEFAULT TRUE;
