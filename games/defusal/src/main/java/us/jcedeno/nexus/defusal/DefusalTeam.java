package us.jcedeno.nexus.defusal;

enum DefusalTeam {
    EMBER, TIDE;

    DefusalTeam other() {
        return this == EMBER ? TIDE : EMBER;
    }
}
