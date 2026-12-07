import java.util.Scanner;

/**
 * Original reference solution for Problem 1 (Sum of Array).
 */
public class Original {
    public static long computeArraySum(long[] values) {
        long total = 0L;
        for (int i = 0; i < values.length; i++) {
            total += values[i];
        }
        return total;
    }

    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);
        if (!sc.hasNextInt()) {
            return;
        }
        int n = sc.nextInt();
        long[] numbers = new long[n];
        for (int i = 0; i < n; i++) {
            numbers[i] = sc.nextLong();
        }
        long answer = computeArraySum(numbers);
        System.out.println(answer);
    }
}
