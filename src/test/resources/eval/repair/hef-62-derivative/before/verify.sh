#!/bin/bash
set -e
cd "$(dirname "$0")"
rm -rf .classes
mkdir -p .classes
javac -d .classes *.java
java -cp .classes SolutionCheck
echo OK
