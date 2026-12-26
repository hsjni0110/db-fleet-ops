/** 새 요청·화면 종료 시 이전 요청을 취소하고, 취소를 무시한 응답도 반영하지 않습니다. */
export function latestRequest() {
  let controller: AbortController | undefined;
  let generation = 0;
  return {
    cancel() {
      generation += 1;
      controller?.abort();
    },
    async run<T>(
      load: (signal: AbortSignal) => Promise<T>,
      apply: (value: T) => void,
      fail: (error: unknown) => void,
    ) {
      controller?.abort();
      controller = new AbortController();
      const signal = controller.signal;
      const ticket = ++generation;
      try {
        const value = await load(signal);
        if (ticket === generation && !signal.aborted) apply(value);
      } catch (error) {
        if (ticket === generation && !signal.aborted) fail(error);
      }
    },
  };
}
