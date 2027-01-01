"""Create Mesa workers only for actual jobs.

Use --trace-only on Manet, which has a different kbase implementation.
Apply to a disposable source tree before running Ninja.
"""
import argparse
from pathlib import Path

cli = argparse.ArgumentParser(description=__doc__)
cli.add_argument("root", type=Path)
cli.add_argument("--trace-only", action="store_true")
args = cli.parse_args()
root = args.root
trace = root / "src/util/perf/u_trace.c"
csf = root / "src/panfrost/lib/kmod/kbase_kmod.c"
u = trace.read_text()

# A disabled Mesa trace queue used to leave traceq0 alive during GPU device
# discovery. Clients that must enter a sandbox single-threaded then abort.
# Perfetto can attach later, so leave its activation hook unchanged.
old = "#else\n   queue_init(utctx);\n#endif"
new = """#else
   /* NG: no queue for disabled tracing. */
   if (p_atomic_read_relaxed(&utctx->enabled_traces) & U_TRACE_TYPE_REQUIRE_QUEUING)
      queue_init(utctx);
#endif"""
if args.trace_only:
    if u.count(old) == 1 and new not in u:
        trace.write_text(u.replace(old, new))
    elif u.count(new) != 1 or old in u:
        raise RuntimeError("unexpected trace context")
    raise SystemExit(0)

c = csf.read_text()
marker = "/* NG: start CSF before publishing work, v3. */"
if "/* NG: start CSF" in c or "/* NG: no queue for disabled tracing. */" in u:
    checks = [marker, "int ng_export_heap;", "ng_export_heap = kbase_dev->csf",
              "close(kbase_dev->ng_export_heap);", "int heap_fd = cached ?",
              "if (!cached)\n      close(heap_fd);", "c->preparing++;",
              "idle_timeout = !busy && ret == 0;", "pthread_detach(pthread_self())"]
    if (any(c.count(key) != 1 for key in checks) or c.count("c->preparing--;") != 2
            or u.count("/* NG: no queue for disabled tracing. */") != 1):
        raise RuntimeError("incomplete G2 worker update, use a fresh source tree")
    raise SystemExit(0)

if u.count(old) != 1:
    raise RuntimeError("unexpected trace context")
u = u.replace(old, new)

# Group creation allocates the device resources as usual. Defer the
# worker until a valid submission, before modifying any ring or seqno.
# Teardown already joins only a started worker. Keep every fence, wait,
# callback, group-fault notification and queue-kick on the upstream path.
start = c.index("   if (!c->thread_started) {", c.index("list_addtail(&g->link, &c->groups);"))
end = c.index("   return g;", start)
if c[start:end].count("pthread_create(&c->thread, NULL, kbase_csf_thread, kdev)") != 1:
    raise RuntimeError("unexpected CSF group creation")
c = c[:start] + "   pthread_mutex_unlock(&c->lock);\n" + c[end:]
point = "   const bool faulted = g->faulted;"
if c.count(point) != 1 or not c[:c.index(point)].endswith("      pthread_cond_wait(&c->cond, &c->lock);\n"):
    raise RuntimeError("unexpected CSF submit lock")
c = c.replace(point, "   " + marker + """
   if (!c->thread_started && !g->faulted && mask) {
      if (c->stop || pthread_create(&c->thread, NULL, kbase_csf_thread, kdev)) {
         pthread_mutex_unlock(&c->lock);
         mesa_loge("kbase: CSF event thread unavailable at first submit");
         return 0;
      }
      c->thread_started = true;
   }
   if (!g->faulted && mask)
      c->preparing++;
""" + point)

# The submitter drops the lock to reserve and write the rings. A transient
# empty queue during that interval must not let the event thread retire.
c = c.replace("   bool thread_started, stop;", "   bool thread_started, stop;\n   unsigned preparing;")
lo = c.index("   /* Same-group semaphore waits,", c.index(marker))
hi = c.index("   sub.seq = g->next_seq++;", lo)
if c[lo:hi].count("return 0;") != 3:
    raise RuntimeError("unexpected CSF reservation failures")
c = (c[:lo] + c[lo:hi].replace("return 0;", "goto reserve_failed;") +
     "   c->preparing--;\n" + c[hi:])
ret = "   kbase_csf_wake(c);\n   return sub.seq;"
if c.count(ret) != 1:
    raise RuntimeError("unexpected CSF completion")
c = c.replace(ret, ret + """

reserve_failed:
   pthread_mutex_lock(&c->lock);
   c->preparing--;
   pthread_mutex_unlock(&c->lock);
   return 0;""")

# Poll timeout only, never a fence timeout. Re-check under the same lock as
# submit and teardown. If finish has claimed this worker it must join it.
c = c.replace("   unsigned polls = 0;", """   unsigned polls = 0;
   bool idle_timeout = false;
   pthread_setname_np(pthread_self(), "g2-csf");""", 1)
c = c.replace("      const bool stop = c->stop && !busy;", """
      if (idle_timeout && !busy && !c->preparing && !c->stop &&
          pthread_detach(pthread_self()) == 0) {
         c->thread_started = false;
         pthread_mutex_unlock(&c->lock);
         return NULL;
      }
      const bool stop = c->stop && !busy;""")
poll = "      const int ret = poll(pfds, nr_fds, busy ? 2 : 50);"
c = c.replace(poll, poll + "\n      idle_timeout = !busy && ret == 0;")
if c.count("idle_timeout") != 3 or c.index("bool idle_timeout") < c.index("kbase_csf_thread(void *arg)"):
    raise RuntimeError("unexpected CSF event loop")

# Keep the allocator for the lifetime of the importing device. The display
# lease grants read access to the uncached heap only. WB exports still need
# their own allocator; never silently change CPU coherency.
for original, replacement in [
    ("struct kbase_kmod_dev {", "struct kbase_kmod_dev {\n   int ng_export_heap;"),
    ("   return &kbase_dev->base;", """   kbase_dev->ng_export_heap = kbase_dev->csf
      ? open("/dev/dma_heap/system-uncached", O_RDONLY | O_CLOEXEC) : -1;
   return &kbase_dev->base;"""),
    ("   kbase_csf_dev_finish(kbase_dev);", """   kbase_csf_dev_finish(kbase_dev);
   if (kbase_dev->ng_export_heap >= 0)
      close(kbase_dev->ng_export_heap);"""),
    ("   int heap_fd = open(heap, O_RDONLY | O_CLOEXEC);", """   const bool cached = !(flags & PAN_KMOD_BO_FLAG_WB_MMAP) &&
                       kbase_dev->ng_export_heap >= 0;
   int heap_fd = cached ? kbase_dev->ng_export_heap : open(heap, O_RDONLY | O_CLOEXEC);"""),
    ("   close(heap_fd);", "   if (!cached)\n      close(heap_fd);"),
]:
    if c.count(original) != 1:
        raise RuntimeError("unexpected G2 DMA allocator: " + original)
    c = c.replace(original, replacement)
trace.write_text(u)
csf.write_text(c)
