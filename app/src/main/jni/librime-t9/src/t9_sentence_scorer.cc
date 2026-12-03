#include "t9_sentence_scorer.h"

namespace rime {
bool T9RequestSentenceScores(const std::string&, const std::vector<std::string>&,
                             std::vector<double>*) {
  return false;
}
int T9SentenceRefinementState() { return 0; }
void T9CancelSentenceScores() {}
bool T9RefiningSentences() { return false; }
void T9SetRefiningSentences(bool) {}
void T9ReleaseSentenceScorer() {}
void T9SetGrammarStatus(bool) {}
std::string T9ScoringStatus() { return "disabled"; }
bool T9SentenceScorerReady() { return false; }
}  // namespace rime
