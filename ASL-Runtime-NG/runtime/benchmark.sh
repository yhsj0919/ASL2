root=/data/local/tmp/asl-ng-phase1
native() (
  cd "$root"
  g=$root/fresh
  export DDNATV_ROOT=$g DDNATV_EXEC=$root/libddexec.so DDNATV_REAL_EXE=$g/usr/bin/bash
  export LD_PRELOAD=$root/libddnatv-hook.so PATH=/usr/bin:/bin HOME=/root
  exec ./libddexec.so "$g/usr/lib/ld-linux-aarch64.so.1" ld-linux-aarch64.so.1 --library-path "$g/usr/lib/aarch64-linux-gnu:$g/usr/lib" --argv0 bash "$g/usr/bin/bash" -c "$1"
)
shroot_ref() (
  cd "$root/reference"
  SHROOT_LIBRARY=$PWD/library ./libshroot_cli.so run ubuntu --network none -- /bin/bash -c "$1"
)
file_test='for ((i=0;i<500;i++)); do test -f /etc/os-release && IFS= read -r line < /etc/os-release && test -n "$line" || exit 1; done'
for i in $(seq 1 15); do
 for test in startup files; do
  workload=:
  test "$test" = startup || workload=$file_test
  if [ $((i%2)) -eq 0 ]; then order='shroot_ref native'; else order='native shroot_ref'; fi
  for impl in $order; do
   start=$(date +%s%N)
   "$impl" "$workload" || exit 1
   end=$(date +%s%N)
   printf '%s,%s,%s,%s
' "$i" "$test" "$impl" "$(((end-start)/1000))"
  done
 done
done