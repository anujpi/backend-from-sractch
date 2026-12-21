import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

public class Race {
    static final Object LOCK = new Object();
    static class Account{
        final int id;
        final AtomicLong balance;
        Account(int id, long b) {this .id = id;  balance = new AtomicLong(b);}
    }
    static void transfer(Account from , Account to, long amt) {
        if(withdraw(from,amt)) to.balance.addAndGet(amt);
    }

    static boolean withdraw(Account a, long amt){
        while(true){
            long cur = a.balance.get();
            if(cur < amt) return false;
            if(a.balance.compareAndSet(cur,cur-amt)) return true;
        }
    }

    static long total(Account[] accs) {
        synchronized (LOCK) {
            long s = 0;
            for (var a : accs) s += a.balance.get();
            return s;
        }
    }
    public static void main(String[] args) throws Exception{
        Account[] accs = new Account[10];
        for(int i = 0;i<accs.length;i++) accs[i] = new Account(i,5);
        long before = total(accs);

        long t0 = System.nanoTime();

        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> futures = new ArrayList<>();
        for(int i = 0; i < 1000 ; i++){
            futures.add(pool.submit(()->{
                var r = ThreadLocalRandom.current();
                for(int k = 0; k< 10_000; k++){
                    int f = r.nextInt(10), t = r.nextInt(10);
                    if(f!=t) transfer(accs[f],accs[t],1);
                }
            }));
        }
        for(Future<?> fu : futures) fu.get();
        pool.shutdown();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        long after = total(accs);
        System.out.println(before + " -> " + total(accs) + "  in " + ms + " ms");
        for (var a : accs) if (a.balance.get() < 0) System.out.println("NEGATIVE " + a.id);
    }
}
