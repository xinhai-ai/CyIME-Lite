#include <malloc.h>
#include <rime/dict/mapped_file.h>
#include "t9_ngram_model.h"
#include "t9_sentence_rescore.h"

extern "C" void cyime_reclaim_native_memory() {
  // 1. Release page-table resident pages of read-only mmap dictionary files
  //    (table.bin, prism.bin, reverse.bin). Safe on MAP_SHARED: kernel page
  //    cache retains hot pages when memory allows, while process RSS/PSS drops.
  rime::MappedFile::AdviseDontNeedAll();

  // 2. Release any mapped T9 n-gram pages if ever opened.
  T9NgramModel::ReleaseResidentPages();

  // 3. Clear thread-local rescore caches.
  rime::T9ClearRescoreCache();

  // 4. Return free native heap pages to the OS allocator.
#if defined(__ANDROID__)
#ifdef M_PURGE
  mallopt(M_PURGE, 0);
#endif
#elif defined(__GLIBC__)
  malloc_trim(0);
#endif
}
