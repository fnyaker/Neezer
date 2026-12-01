// The home hero's words, by the hour of the device's clock. The native home
// says the same (mobile/android/feature/home/HomeGreeting.kt).

/** « Bonjour » until 18 h, « Bonsoir » after. */
export function greeting(hour) {
  return hour >= 5 && hour <= 17 ? "Bonjour" : "Bonsoir";
}

/** The Flow's question, naming the part of the day (a non-breaking space before « ? »). */
export function moodQuestion(hour) {
  if (hour >= 5 && hour <= 11) return "Quelle humeur ce matin ?";
  if (hour >= 12 && hour <= 17) return "Quelle humeur cet après-midi ?";
  if (hour >= 18 && hour <= 22) return "Quelle humeur ce soir ?";
  return "Quelle humeur cette nuit ?";
}
