# 문서

**[MySQL 장애 대응과 읽기 확장 실험](ha-dr.md)**부터 읽는다. 목적, 운영 상황, Go Agent 구조, Failover·읽기 확장·PITR의 실험과 트러블슈팅을 한 문서에서 설명한다. 화면과 다이어그램은 본문에 포함했다.

필요할 때만 다음 자료를 참고한다.

- [ADR](adr/README.md): 아키텍처 선택의 근거와 제약
- [운영 절차](../scripts/platform/README.md): 기동·중지·제어부 백업과 복원
- `api/`: 기능별 요청·응답 계약
- `migrations/`: 기존 설치 변경용 SQL
- [실험 증거](evidence/ha/README.md): 본문 결과의 출처와 측정값

과거 단계별 설명과 계획은 삭제했다. 별도 archive는 두지 않는다.
