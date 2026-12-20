const dateTime = new Intl.DateTimeFormat('ru-RU', {
  dateStyle: 'short',
  timeStyle: 'short',
});

// День без времени не должен сдвигаться из-за часового пояса браузера.
const day = new Intl.DateTimeFormat('ru-RU', {
  dateStyle: 'short',
  timeZone: 'UTC',
});

export function formatDateTime(value: string): string {
  return dateTime.format(new Date(value));
}

export function formatDay(value: string): string {
  return day.format(new Date(value));
}
