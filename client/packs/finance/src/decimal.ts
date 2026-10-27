/**
 * Plain-decimal checks on feed values (#295). A single character scan, no regex: the value comes from
 * the feed, and the scan stays linear on any input (measured in order-book-model.test.ts).
 */

const isDigit = (code: number): boolean => code >= 48 && code <= 57;

/** A plain decimal: optional '-', digits, optionally '.' and digits. */
export function isPlainDecimal(s: string): boolean {
  let i = s.startsWith('-') ? 1 : 0;
  const intStart = i;
  while (i < s.length && isDigit(s.charCodeAt(i))) {
    i++;
  }
  if (i === intStart) {
    return false;
  }
  if (i === s.length) {
    return true;
  }
  if (s[i] !== '.') {
    return false;
  }
  i++;
  const fractionStart = i;
  while (i < s.length && isDigit(s.charCodeAt(i))) {
    i++;
  }
  return i === s.length && i > fractionStart;
}

/** A plain decimal above zero, decided on the digits: no float, so no underflow or overflow. */
export function isPositiveDecimal(s: string): boolean {
  if (!isPlainDecimal(s) || s.startsWith('-')) {
    return false;
  }
  for (let i = 0; i < s.length; i++) {
    const code = s.charCodeAt(i);
    if (isDigit(code) && code !== 48) {
      return true;
    }
  }
  return false;
}
