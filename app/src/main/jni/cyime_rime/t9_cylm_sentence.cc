// CyIME Lite: CyLM decoder stripped (no cylm_model.lm / cylm_lexicon.cylx bundled).
// All hooks are zero-cost no-op stubs so cylm/cylm.cpp is not compiled or linked.
#include "t9_cylm_sentence.h"

namespace rime {

void T9ApplyCylmSentence(CylmModel*, bool, const string&, const string&,
                         Dictionary*, const Language*, size_t,
                         const an<PhraseSyllabifier>&, deque<an<Sentence>>*) {}

void T9CylmSetBudget(int) {}
void T9CylmSetGuardUnknownWords(bool) {}
bool T9CylmGate(CylmModel*, const string&, const string&) { return false; }
bool T9CylmEnabled() { return false; }
void T9CylmWarm(CylmModel*) {}
void T9CylmLearn(CylmModel*, const string&) {}
void T9CylmLearnInto(CylmModel*, const string&) {}
int T9CylmForget(const string&, int) { return 0; }
void T9CylmSyncWords(CylmModel*, const string&) {}
void T9CylmPrefetch(CylmModel*, const string&, const string&) {}

}  // namespace rime
