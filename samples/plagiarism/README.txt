Plagiarism Test Samples (Problem 1: Sum of Array)
================================================

Submit these files to Problem 1 under different usernames (e.g., alice, bob, charlie):

1. Original.java
   - Reference AC solution using Scanner + array + helper method.

2. RenamedCopy.java
   - Copy of Original.java with renamed class, method, and local variables,
     changed comments, and altered whitespace.
   - Should trigger a FLAGGED match (>= 80% similarity) on the server console,
     in `logs/plagiarism.log`, and in the admin `plagiarism` command.

3. DifferentSolution.java
   - Genuinely different AC solution using a BufferedInputStream byte parser
     and streaming while-loop.
   - Should NOT trigger a plagiarism flag (< 80% similarity).
