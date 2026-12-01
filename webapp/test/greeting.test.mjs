import { test } from "node:test";
import assert from "node:assert/strict";
import { greeting, moodQuestion } from "../src/lib/greeting.js";

test("the hero's question names the part of the day", () => {
  assert.equal(moodQuestion(8), "Quelle humeur ce matin ?");
  assert.equal(moodQuestion(15), "Quelle humeur cet après-midi ?");
  assert.equal(moodQuestion(20), "Quelle humeur ce soir ?");
  assert.equal(moodQuestion(1), "Quelle humeur cette nuit ?");
});

test("the greeting turns to Bonsoir in the evening", () => {
  assert.equal(greeting(9), "Bonjour");
  assert.equal(greeting(19), "Bonsoir");
  assert.equal(greeting(2), "Bonsoir");
});
