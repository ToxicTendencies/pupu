@echo off
set PATH=C:\Program Files\nodejs;%PATH%
set LAYERO_TOKEN=layero_ci_oWVv9X1o5HLQSeLWG5QNzHyGWqTNrPjT7WDsa0VyVTs
cd /d I:\pr\opencode\pupu-watch\pupu-watch\backend
npx layero@latest deploy --json --project 47ed862e-23b3-477a-85c7-0efa7daa784b
