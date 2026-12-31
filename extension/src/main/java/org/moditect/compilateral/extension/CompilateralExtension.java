package org.moditect.compilateral.extension;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

import javax.inject.Named;
import javax.inject.Singleton;

import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Plugin;
import org.apache.maven.project.MavenProject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Makes the `maven-compiler-plugin` of every project in the build use the `compilateral` compiler, without a change
/// to its POM. A compiler id the build names itself, on the command line or as a POM property, wins.
@Named("compilateral")
@Singleton
public class CompilateralExtension extends AbstractMavenLifecycleParticipant {

    private static final Logger LOG = LoggerFactory.getLogger(CompilateralExtension.class);
    private static final String COMPILER_ID = "maven.compiler.compilerId";

    @Override
    public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        String chosen = session.getUserProperties().getProperty(COMPILER_ID);
        if (chosen != null && !chosen.equals("compilateral")) {
            LOG.info("compilateral: not used, the build selects compiler '{}'", chosen);
            return;
        }
        String version = version();
        int n = 0;
        for (MavenProject project : session.getProjects()) {
            Plugin compiler = project.getPlugin("org.apache.maven.plugins:maven-compiler-plugin");
            if (compiler == null || project.getProperties().containsKey(COMPILER_ID)) {
                continue;
            }
            if (compiler.getVersion() == null || !compiler.getVersion().startsWith("3.")) {
                LOG.warn("compilateral: not used for {}, it needs maven-compiler-plugin 3.x but found {}", project.getArtifactId(), compiler.getVersion());
                continue;
            }
            Dependency backend = new Dependency();
            backend.setGroupId("org.moditect.compilateral");
            backend.setArtifactId("compilateral-compiler");
            backend.setVersion(version);
            compiler.addDependency(backend);
            project.getProperties().setProperty(COMPILER_ID, "compilateral");
            n++;
        }
        LOG.info("compilateral {}: enabled for {} projects", version, n);
    }

    private static String version() throws MavenExecutionException {
        try (InputStream in = CompilateralExtension.class.getResourceAsStream("build.properties")) {
            Properties p = new Properties();
            p.load(in);
            return p.getProperty("version");
        }
        catch (IOException e) {
            throw new MavenExecutionException("Cannot read the version of compilateral", e);
        }
    }
}
