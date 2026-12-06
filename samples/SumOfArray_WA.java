import java.util.*;
public class Main {
    public static void main(String[] a) {
        int sum=0;
        Scanner s = new Scanner(System.in);
        int n = s.nextInt();
        for (int i = 0; i < n; i++) sum += s.nextInt();
        System.out.println(sum);
    }
}