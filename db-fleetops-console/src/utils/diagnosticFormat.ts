// One format across executions, lock evidence, plans and traces.
export const diagnosticNumber = (value: unknown) => value == null ? '미수집' : Number(value).toLocaleString('ko-KR', { maximumFractionDigits: 6 });
export const diagnosticDuration = (value: unknown) => value == null ? '미수집' : Number(value) > 0 && Number(value) < 0.001 ? '<0.001 s' : `${Number(value).toLocaleString('ko-KR', { minimumFractionDigits: 3, maximumFractionDigits: 3 })} s`;
export const diagnosticTime = (value: unknown) => {
  if (!value) return '미수집';
  const date = new Date(String(value));
  if (Number.isNaN(date.getTime())) return '미수집';
  return new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Seoul', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false }).format(date);
};
