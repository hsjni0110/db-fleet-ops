package port

import "errors"

// ErrNoSideEffect는 외부 변경을 시작하기 전에 거절된 명령을 구분한다.
var ErrNoSideEffect = errors.New("외부 실행 전 검증 실패")
