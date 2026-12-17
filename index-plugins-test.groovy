#!/usr/bin/env groovy

// Tests of what index-plugins.groovy records of the Forge feature pack of a plugin jar.
// Run with: groovy index-plugins-test.groovy
// The classes of the indexer are compiled from the script beside this one, which is not run: no
// plugin file is read or written and nothing is downloaded but the library the indexer grabs.

import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

def script = new File(getClass().protectionDomain.codeSource.location.toURI()).parentFile
def shell = new GroovyShell()
shell.parse(new File(script, 'index-plugins.groovy'))
utils = shell.classLoader.loadClass('Utils')
directory = File.createTempDir('index-plugins-test')
failures = []
count = 0

/** What the indexer makes of a jar with this descriptor: the `pack` it records, and what it says on the standard error. */
Map read(String descriptor) {
    def jar = new File(directory, "plugin-${++count}.jar")
    new ZipOutputStream(jar.newOutputStream()).withCloseable { zip ->
        zip.putNextEntry(new ZipEntry('META-INF/grails-forge/feature.yml'))
        zip << descriptor.bytes
        zip.closeEntry()
    }
    def said = new ByteArrayOutputStream()
    def err = System.err
    System.err = new PrintStream(said, true)
    try {
        def pack = new ZipFile(jar).withCloseable { zip -> utils.readForgePack(zip, jar, "https://repo.example/${jar.name}") }
        return [pack: pack, said: said.toString()]
    }
    finally {
        System.err = err
    }
}

String feature(String more) {
    """\
format: 1
kind: feature
name: my-feature
templateApi: 1
compatibility:
  grails: '[10.0.0,11.0.0)'
  forge: '[10.0.0,11.0.0)'
$more
"""
}

String preset(String more) {
    feature(more).replace('kind: feature', 'kind: preset').replace('my-feature', 'my-preset')
}

void test(String name, Closure body) {
    try {
        body()
        println "passed: $name"
    }
    catch(Throwable ex) {
        failures << name
        println "FAILED: $name\n  ${ex.message}"
    }
}

test('a feature for every type of application has no applicationTypes') {
    def result = read(feature(''))
    assert result.pack.kind == 'feature'
    assert result.pack.name == 'my-feature'
    assert !result.pack.containsKey('applicationTypes')
    assert result.pack.sha256 ==~ /[0-9a-f]{64}/
    assert result.said == ''
}

test('each of the five types of application of Grails 10 is recorded without a warning') {
    def result = read(feature('applicationTypes: [web, rest-api, web-plugin, plugin, rest-api-plugin]'))
    assert result.pack.applicationTypes == ['web', 'rest-api', 'web-plugin', 'plugin', 'rest-api-plugin']
    assert result.said == ''
}

test('a pack for web and rest-api-plugin keeps its entry') {
    def result = read(feature('applicationTypes: [web, rest-api-plugin]'))
    assert result.pack != null
    assert result.pack.applicationTypes == ['web', 'rest-api-plugin']
    assert result.said == ''
}

test('a type named twice is recorded once') {
    assert read(feature('applicationTypes: [web, rest-api, web]')).pack.applicationTypes == ['web', 'rest-api']
}

test('a type this indexer does not know is recorded beside the others, with a warning') {
    def result = read(feature('applicationTypes: [web, batch-job]'))
    assert result.pack != null
    assert result.pack.applicationTypes == ['web', 'batch-job']
    assert result.said.startsWith('WARNING: ')
    assert result.said.contains('[batch-job]')
    assert result.said.contains("'applicationTypes'")
    assert result.said.contains('https://repo.example/')
}

test('applicationTypes that cannot be names of types cost the pack its entry, with a warning') {
    ['applicationTypes: []', 'applicationTypes: web', 'applicationTypes: [web, 9]', 'applicationTypes: [web, "Not A Type"]',
     'applicationTypes: [web, [plugin]]', 'applicationTypes:', "applicationTypes: [${(1..21).collect { "type-$it" }.join(', ')}]"].each {
        def result = read(feature(it))
        assert result.pack == null : it
        assert result.said.startsWith('WARNING: Ignoring the Forge feature pack of https://repo.example/') : it
        assert result.said.contains("'applicationTypes'") : it
    }
}

test('the one type of application of a preset is recorded as its applicationTypes') {
    ['web', 'rest-api', 'web-plugin', 'plugin', 'rest-api-plugin'].each {
        def result = read(preset("applicationType: $it"))
        assert result.pack.kind == 'preset'
        assert result.pack.name == 'my-preset'
        assert result.pack.applicationTypes == [it]
        assert !result.pack.containsKey('applicationType')
        assert result.said == ''
    }
}

test('a preset for a type this indexer does not know is recorded with a warning') {
    def result = read(preset('applicationType: batch-job'))
    assert result.pack.applicationTypes == ['batch-job']
    assert result.said.startsWith('WARNING: ')
    assert result.said.contains("'applicationType'")
}

test('a preset that names no type of application, or what is none, gets no entry, with a warning') {
    ['', 'applicationType: [web]', 'applicationType: 9', 'applicationType: "Not A Type"', 'applicationTypes: [web]'].each {
        def result = read(preset(it))
        assert result.pack == null : it
        assert result.said.startsWith('WARNING: Ignoring the Forge feature pack of https://repo.example/') : it
        assert result.said.contains("'applicationType'") : it
    }
}

test('a feature is not given the applicationType only a preset has') {
    def result = read(feature('applicationType: web'))
    assert result.pack != null
    assert !result.pack.containsKey('applicationTypes')
    assert !result.pack.containsKey('applicationType')
}

test('a descriptor that cannot be used still gets no entry, with a warning') {
    def result = read(feature('').replace('kind: feature', 'kind: theme'))
    assert result.pack == null
    assert result.said.startsWith('WARNING: Ignoring the Forge feature pack of')
}


// What follows reads jars over HTTP, as the indexer does, from a Maven repository on the loopback interface

def repository = new File(directory, 'repository')
def server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress(InetAddress.loopbackAddress, 0), 0)
requested = []
server.createContext('/') { exchange ->
    requested << exchange.requestURI.path
    def file = new File(repository, exchange.requestURI.path)
    if (file.file) {
        exchange.responseHeaders.add('Last-Modified', 'Fri, 20 Nov 2026 10:00:00 GMT')
        if (exchange.requestMethod == 'HEAD') {
            exchange.sendResponseHeaders(200, -1)
        }
        else {
            exchange.sendResponseHeaders(200, file.length())
            exchange.responseBody << file.bytes
        }
    }
    else {
        exchange.sendResponseHeaders(404, -1)
    }
    exchange.close()
}
server.start()
repositoryUrl = "http://127.0.0.1:${server.address.port}"

/** Publishes an artifact of example:<plugin> to the repository: a zip file with these entries. */
void publish(File repository, String plugin, String version, String suffix, Map<String, String> entries) {
    def file = new File(repository, "example/$plugin/$version/$plugin-$version$suffix")
    file.parentFile.mkdirs()
    new ZipOutputStream(file.newOutputStream()).withCloseable { zip ->
        entries.each { name, text ->
            zip.putNextEntry(new ZipEntry(name))
            zip << text.bytes
            zip.closeEntry()
        }
    }
    def versions = new File(repository, "example/$plugin").listFiles().findAll { it.directory }*.name.sort()
    new File(repository, "example/$plugin/maven-metadata.xml").text =
            "<metadata><versioning><versions>${versions.collect { "<version>$it</version>" }.join()}</versions></versioning></metadata>"
}

/** Runs the body and gives what it returns and what the indexer said on the standard error meanwhile. */
Map saying(Closure body) {
    def said = new ByteArrayOutputStream()
    def err = System.err
    def out = System.out
    System.err = new PrintStream(said, true)
    System.out = new PrintStream(new ByteArrayOutputStream())
    try {
        return [result: body(), said: said.toString()]
    }
    finally {
        System.err = err
        System.out = out
    }
}

/** Writes a plugin file, has the indexer process it and gives the plugin as the file then has it, and what was said. */
Map index(String plugin, String versions = '', boolean rescan = false) {
    def file = new File(directory, "grails-plugins/example/${plugin}.yml")
    file.parentFile.mkdirs()
    file.text = "coords: example:$plugin\nmaven-repo: $repositoryUrl\n$versions"
    utils.FORGE_PACK_HOLDERS.clear()
    def run = saying {
        utils.registerForgePackNames(new File(directory, 'grails-plugins'))
        utils.processPluginFile(file, rescan)
    }
    [plugin: new org.yaml.snakeyaml.Yaml().load(file.text), said: run.said]
}

String descriptorXml = "<plugin name='p' grailsVersion='10.0.0 &gt; *'/>"

test('a plugin descriptor that cannot be read does not cost the jar its pack, nor the run') {
    ['<plugin grailsVersion=', '<!DOCTYPE plugin [<!ENTITY x "y">]><plugin grailsVersion="&x;"/>'].each { xml ->
        publish(repository, 'broken-descriptor', '1.0.0', '.jar', ['META-INF/grails-forge/feature.yml': feature('').replace('my-feature', 'broken-descriptor'), 'META-INF/grails-plugin.xml': xml])
        def indexed = index('broken-descriptor')
        def version = indexed.plugin.versions[0]
        assert version.version == '1.0.0'
        assert version.pack.name == 'broken-descriptor' : xml
        assert !version.containsKey('grailsVersion') : xml
        assert indexed.said.contains('WARNING: Ignoring the plugin descriptor of ') : xml
    }
}

test('a main jar with a pack and no plugin descriptor leaves the grailsVersion to the plain jar') {
    publish(repository, 'pack-in-main', '1.0.0', '.jar', ['META-INF/grails-forge/feature.yml': feature('').replace('my-feature', 'pack-in-main')])
    publish(repository, 'pack-in-main', '1.0.0', '-plain.jar', ['META-INF/grails-plugin.xml': descriptorXml])
    def indexed = index('pack-in-main')
    assert indexed.plugin.versions[0].pack.name == 'pack-in-main'
    assert indexed.plugin.versions[0].grailsVersion == '10.0.0 > *'
    assert indexed.said == ''
}

test('a version with a pack and no plugin descriptor anywhere is recorded with the pack, and a warning') {
    publish(repository, 'pack-only', '1.0.0', '.jar', ['META-INF/grails-forge/feature.yml': feature('').replace('my-feature', 'pack-only')])
    def indexed = index('pack-only')
    assert indexed.plugin.versions[0].pack.name == 'pack-only'
    assert !indexed.plugin.versions[0].containsKey('grailsVersion')
    assert indexed.said.contains('WARNING: No grailsVersion found for example:pack-only:1.0.0')
}

test('a pack is read from the main jar only: one in the plain jar is not looked at') {
    publish(repository, 'pack-in-plain', '1.0.0', '.jar', ['other.txt': ''])
    publish(repository, 'pack-in-plain', '1.0.0', '-plain.jar', ['META-INF/grails-forge/feature.yml': 'not: [a pack', 'META-INF/grails-plugin.xml': descriptorXml])
    def indexed = index('pack-in-plain')
    assert !indexed.plugin.versions[0].containsKey('pack')
    assert indexed.plugin.versions[0].grailsVersion == '10.0.0 > *'
    assert indexed.said == ''
}

test('the name of a pack belongs to the first plugin that is indexed with it') {
    publish(repository, 'first', '1.0.0', '.jar', ['META-INF/grails-forge/feature.yml': feature('').replace('my-feature', 'shared-name'), 'META-INF/grails-plugin.xml': descriptorXml])
    publish(repository, 'second', '1.0.0', '.jar', ['META-INF/grails-forge/feature.yml': feature('').replace('my-feature', 'shared-name'), 'META-INF/grails-plugin.xml': descriptorXml])
    publish(repository, 'second', '1.1.0', '.jar', ['META-INF/grails-forge/feature.yml': preset('applicationType: web').replace('my-preset', 'shared-name'), 'META-INF/grails-plugin.xml': descriptorXml])
    assert index('first').plugin.versions[0].pack.name == 'shared-name'
    def indexed = index('second')
    def versions = indexed.plugin.versions.collectEntries { [it.version, it] }
    assert !versions['1.0.0'].containsKey('pack')
    assert versions['1.0.0'].grailsVersion == '10.0.0 > *'
    assert indexed.said.contains("WARNING: Ignoring the Forge feature pack of example:second:1.0.0: its name, the feature 'shared-name', is that of a pack of example:first")
    // a preset is selected apart from a feature, so it can have the name of one
    assert versions['1.1.0'].pack.kind == 'preset'
    // a later version of the plugin that holds the name keeps it
    publish(repository, 'first', '1.1.0', '.jar', ['META-INF/grails-forge/feature.yml': feature('').replace('my-feature', 'shared-name'), 'META-INF/grails-plugin.xml': descriptorXml])
    def later = index('first', new File(directory, 'grails-plugins/example/first.yml').text.readLines().drop(2).join('\n'))
    assert later.plugin.versions*.pack*.name == ['shared-name', 'shared-name']
    assert later.said == ''
}

test('two plugins that have one name in their files already are reported and both kept') {
    def pack = "    pack: {format: 1, kind: feature, name: had-twice, templateApi: 1, compatibility: {grails: '[10,11)', forge: '[10,11)'}, sha256: ${'a' * 64}}"
    new File(directory, 'grails-plugins/example/had-twice-a.yml').text = "coords: example:had-twice-a\nversions:\n  - version: 1.0.0\n$pack\n"
    def indexed = index('had-twice-b', "versions:\n  - version: 1.0.0\n$pack\n")
    assert indexed.plugin.versions[0].pack.name == 'had-twice'
    assert indexed.said.contains("the feature 'had-twice'")
    assert indexed.said.contains('The Grails CLI refuses a name that more than one plugin has')
    new File(directory, 'grails-plugins/example/had-twice-a.yml').delete()
}

test('--rescan-packs adds the pack of a version that is already present, and reads no version twice') {
    publish(repository, 'rescanned', '1.0.0', '.jar', ['META-INF/grails-forge/feature.yml': feature('').replace('my-feature', 'rescanned'), 'META-INF/grails-plugin.xml': descriptorXml])
    publish(repository, 'rescanned', '1.1.0', '.jar', ['META-INF/grails-plugin.xml': descriptorXml])
    def present = "versions:\n  - version: 1.0.0\n    grailsVersion: 9.0.0 > *\n"
    assert !index('rescanned', present).plugin.versions.any { it.containsKey('pack') }
    requested.clear()
    def indexed = index('rescanned', present, true)
    def versions = indexed.plugin.versions.collectEntries { [it.version, it] }
    assert versions['1.0.0'].pack.name == 'rescanned'
    assert versions['1.0.0'].grailsVersion == '9.0.0 > *'
    assert !versions['1.1.0'].containsKey('pack')
    assert requested.count { it.endsWith('rescanned-1.1.0.jar') } == 2 // one HEAD for the date and one GET
    assert indexed.said == ''
}

test('--rescan-packs replaces a pack that is not what the jar has, and removes one of a jar without a pack') {
    publish(repository, 'by-hand', '1.0.0', '.jar', ['META-INF/grails-forge/feature.yml': feature('').replace('my-feature', 'by-hand'), 'META-INF/grails-plugin.xml': descriptorXml])
    publish(repository, 'by-hand', '1.1.0', '.jar', ['META-INF/grails-plugin.xml': descriptorXml])
    def written = { String version -> "  - version: $version\n    pack: {format: 1, kind: feature, name: spring-security-core, templateApi: 1, " +
            "compatibility: {grails: '[10,11)', forge: '[10,11)'}, sha256: ${'a' * 64}}\n" }
    def byHand = "versions:\n${written('1.1.0')}${written('1.0.0')}"
    assert index('by-hand', byHand).plugin.versions*.pack*.name == ['spring-security-core', 'spring-security-core']
    def indexed = index('by-hand', byHand, true)
    def versions = indexed.plugin.versions.collectEntries { [it.version, it] }
    assert versions['1.0.0'].pack.name == 'by-hand'
    assert versions['1.0.0'].pack.sha256 != 'a' * 64
    assert !versions['1.1.0'].containsKey('pack')
    assert indexed.said.contains('WARNING: The pack of example:by-hand:1.0.0 was not what the indexer records of its jar and is replaced')
    assert indexed.said.contains('WARNING: The pack of example:by-hand:1.1.0 was not what the indexer records of its jar and is removed')
    // a pack that is what the jar has is left as it is, and so is one whose jar cannot be downloaded
    def again = index('by-hand', new File(directory, 'grails-plugins/example/by-hand.yml').text.readLines().drop(2).join('\n') +
            "\n${written('0.9.0')}", true)
    assert again.plugin.versions.collectEntries { [it.version, it.pack?.name] } == ['1.1.0': null, '1.0.0': 'by-hand', '0.9.0': 'spring-security-core']
    assert !again.said.contains('WARNING')
}

server.stop(0)
directory.deleteDir()
if (failures) {
    System.err.println("${failures.size()} of the tests failed: $failures")
    System.exit(1)
}
println 'All tests passed'
