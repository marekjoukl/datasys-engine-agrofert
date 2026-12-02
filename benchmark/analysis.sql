CREATE TABLE logs (timestamp STRING, sessionId STRING, statementNumber LONG, threadId LONG,
                   logLevel STRING, className STRING, logMessage STRING);
CREATE TABLE runs (r_session STRING, r_config STRING, r_repetition LONG);
COPY logs FROM '../results/benchmark-log.csv';
COPY runs FROM '../results/runs.csv';
SELECT * FROM logs, runs WHERE sessionId = r_session AND className = 'HashJoinOperator';
SELECT * FROM logs, runs WHERE sessionId = r_session AND className = 'Executor';
