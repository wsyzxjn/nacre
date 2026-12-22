OUT ?= build/native
JDK = $(if $(JAVA_HOME),$(JAVA_HOME),/opt/homebrew/opt/openjdk@25)
NACRE_JAR = nacre-$(shell python3 -c 'import json; print(json.load(open("native/game/fabric.mod.json"))["version"])').jar
GRADLE = ./gradlew --offline -Dorg.gradle.java.home=$(JDK)

.PHONY: game
game:
	$(GRADLE) jar
	mkdir -p "$(OUT)"
	cp "build/libs/$(NACRE_JAR)" "$(OUT)/"
