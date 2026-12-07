import java.util.Scanner;

// Renamed variables and formatting copy of Original.java
public class RenamedCopy {
    public static long sumElements(long[] items) {
        long runningSum = 0L;
        for (int idx = 0; idx < items.length; idx++) {
            runningSum += items[idx];
        }
        return runningSum;
    }

    public static void main(String[] cliArgs) {
        Scanner input = new Scanner(System.in);
        if (!input.hasNextInt()) { return; }
        int count = input.nextInt();
        long[] buffer = new long[count];
        for (int k = 0; k < count; k++) { buffer[k] = input.nextLong(); }
        long output = sumElements(buffer);
        System.out.println(output);
    }
}
