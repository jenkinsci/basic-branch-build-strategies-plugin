/*
 * The MIT License
 *
 * Copyright (c) 2018, CloudBees, Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package jenkins.branch.buildstrategies.basic;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.TaskListener;
import hudson.util.FormValidation;
import hudson.util.LogTaskListener;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import jenkins.branch.BranchBuildStrategy;
import jenkins.branch.BranchBuildStrategyDescriptor;
import jenkins.scm.api.SCMHead;
import jenkins.scm.api.SCMRevision;
import jenkins.scm.api.SCMSource;
import jenkins.scm.api.mixin.TagSCMHead;
import org.apache.commons.lang3.StringUtils;
import org.jenkinsci.Symbol;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.DoNotUse;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.QueryParameter;

/**
 * A {@link BranchBuildStrategy} that builds tags.
 *
 * @since 1.0.0
 */
public class TagBuildStrategyImpl extends BranchBuildStrategy {
    private final long atLeastMillis;
    private final long atMostMillis;

    // Older persisted configurations do not contain this field. XStream leaves it null when
    // loading those configurations, so all runtime access must preserve the blank-filter behavior.
    private final String tagNamePattern;

    private transient Pattern compiledTagNamePattern;

    /**
     * Our constructor.
     *
     * @param atLeastDays the number of days old that the tag must be before it is considered for automatic build
     * @param atMostDays the number of days old that the tag must be after which it is no longer considered for automatic build.
     */
    public TagBuildStrategyImpl(@CheckForNull String atLeastDays, @CheckForNull String atMostDays) {
        this(atLeastDays, atMostDays, "");
    }

    /**
     * Creates a tag build strategy with age and tag-name filtering.
     *
     * @param atLeastDays the number of days old that the tag must be before it is considered for automatic build
     * @param atMostDays the number of days old that the tag must be after which it is no longer considered for automatic build
     * @param tagNamePattern a Java regular expression that must match the complete tag name, or blank to disable filtering
     */
    @DataBoundConstructor
    public TagBuildStrategyImpl(
            @CheckForNull String atLeastDays, @CheckForNull String atMostDays, @CheckForNull String tagNamePattern) {
        this(
                TimeUnit.DAYS,
                Long.parseLong(StringUtils.defaultIfBlank(atLeastDays, "-1")),
                Long.parseLong(StringUtils.defaultIfBlank(atMostDays, "-1")),
                tagNamePattern);
    }

    /**
     * Constructor for testing.
     *
     * @param unit    the time units.
     * @param atLeast {@code null} or {@code -1L} to disable filtering by minimum age, otherwise the minimum age
     *                            expressed in the supplied time units.
     * @param atMost  {@code null} or {@code -1L} to disable filtering by maximum age, otherwise the maximum age
     *                expressed in the supplied time units.
     */
    public TagBuildStrategyImpl(@NonNull TimeUnit unit, @CheckForNull Number atLeast, @CheckForNull Number atMost) {
        this(unit, atLeast, atMost, "");
    }

    /**
     * Constructor for testing.
     *
     * @param unit the time units
     * @param atLeast {@code null} or {@code -1L} to disable filtering by minimum age
     * @param atMost {@code null} or {@code -1L} to disable filtering by maximum age
     * @param tagNamePattern a Java regular expression that must match the complete tag name, or blank to disable filtering
     */
    public TagBuildStrategyImpl(
            @NonNull TimeUnit unit,
            @CheckForNull Number atLeast,
            @CheckForNull Number atMost,
            @CheckForNull String tagNamePattern) {
        this.atLeastMillis = atLeast == null || atLeast.longValue() < 0L ? -1L : unit.toMillis(atLeast.longValue());
        this.atMostMillis = atMost == null || atMost.longValue() < 0L ? -1L : unit.toMillis(atMost.longValue());
        this.tagNamePattern = StringUtils.defaultIfBlank(tagNamePattern, "");
        this.compiledTagNamePattern = this.tagNamePattern.isEmpty() ? null : Pattern.compile(this.tagNamePattern);
    }

    @Restricted(DoNotUse.class) // stapler form binding only
    @NonNull
    public String getAtLeastDays() {
        return atLeastMillis >= 0L ? Long.toString(TimeUnit.MILLISECONDS.toDays(atLeastMillis)) : "";
    }

    @Restricted(DoNotUse.class) // stapler form binding only
    @NonNull
    public String getAtMostDays() {
        return atMostMillis >= 0L ? Long.toString(TimeUnit.MILLISECONDS.toDays(atMostMillis)) : "";
    }

    public long getAtLeastMillis() {
        return atLeastMillis;
    }

    public long getAtMostMillis() {
        return atMostMillis;
    }

    @Restricted(DoNotUse.class) // stapler form binding only
    @NonNull
    public String getTagNamePattern() {
        return getEffectiveTagNamePattern();
    }

    @CheckForNull
    public Long getAtLeast(@NonNull TimeUnit unit) {
        return atLeastMillis >= 0L ? unit.convert(atLeastMillis, TimeUnit.MILLISECONDS) : null;
    }

    @CheckForNull
    public Long getAtMost(@NonNull TimeUnit unit) {
        return atMostMillis >= 0L ? unit.convert(atMostMillis, TimeUnit.MILLISECONDS) : null;
    }

    /**
     * {@inheritDoc}
     */
    @Deprecated
    @Override
    public boolean isAutomaticBuild(
            @NonNull SCMSource source,
            @NonNull SCMHead head,
            @NonNull SCMRevision currRevision,
            @CheckForNull SCMRevision prevRevision) {
        return isAutomaticBuild(
                source,
                head,
                currRevision,
                prevRevision,
                new LogTaskListener(Logger.getLogger(getClass().getName()), Level.INFO));
    }

    /**
     * {@inheritDoc}
     */
    @Deprecated
    @Override
    public boolean isAutomaticBuild(
            @NonNull SCMSource source,
            @NonNull SCMHead head,
            @NonNull SCMRevision currRevision,
            @CheckForNull SCMRevision prevRevision,
            @NonNull TaskListener taskListener) {
        return isAutomaticBuild(source, head, currRevision, prevRevision, prevRevision, taskListener);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean isAutomaticBuild(
            @NonNull SCMSource source,
            @NonNull SCMHead head,
            @NonNull SCMRevision currRevision,
            @CheckForNull SCMRevision lastBuiltRevision,
            @CheckForNull SCMRevision lastSeenRevision,
            @NonNull TaskListener taskListener) {
        if (!(head instanceof TagSCMHead)) {
            return false;
        }
        if (!getEffectiveTagNamePattern().isEmpty()
                && !getCompiledTagNamePattern().matcher(head.getName()).matches()) {
            return false;
        }
        if (atLeastMillis >= 0L || atMostMillis >= 0L) {
            if (atMostMillis >= 0L && atLeastMillis > atMostMillis) {
                // stupid configuration that corresponds to never building anything, why did the user add it against
                // our advice?
                return false;
            }
            long tagAge = System.currentTimeMillis() - ((TagSCMHead) head).getTimestamp();
            if (atMostMillis >= 0L && tagAge > atMostMillis) {
                return false;
            }
            if (atLeastMillis >= 0L && tagAge < atLeastMillis) {
                return false;
            }
        }
        return true;
    }

    private Pattern getCompiledTagNamePattern() {
        String effectiveTagNamePattern = getEffectiveTagNamePattern();
        if (compiledTagNamePattern == null && !effectiveTagNamePattern.isEmpty()) {
            compiledTagNamePattern = Pattern.compile(effectiveTagNamePattern);
        }
        return compiledTagNamePattern;
    }

    @NonNull
    private String getEffectiveTagNamePattern() {
        return StringUtils.defaultString(tagNamePattern);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }

        TagBuildStrategyImpl that = (TagBuildStrategyImpl) o;

        if (atLeastMillis != that.atLeastMillis) {
            return false;
        }
        return atMostMillis == that.atMostMillis
                && getEffectiveTagNamePattern().equals(that.getEffectiveTagNamePattern());
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int hashCode() {
        int result = (int) (atLeastMillis ^ (atLeastMillis >>> 32));
        result = 31 * result + (int) (atMostMillis ^ (atMostMillis >>> 32));
        result = 31 * result + getEffectiveTagNamePattern().hashCode();
        return result;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public String toString() {
        return "TagBuildStrategyImpl{" + "atLeast="
                + (atLeastMillis >= 0L ? Util.getTimeSpanString(atLeastMillis) : "n/a") + ", atMost="
                + (atMostMillis >= 0L ? Util.getTimeSpanString(atMostMillis) : "n/a") + ", tagNamePattern=/"
                + getEffectiveTagNamePattern() + "/}";
    }

    /**
     * Our descriptor.
     */
    @Symbol("buildTags")
    @Extension
    public static class DescriptorImpl extends BranchBuildStrategyDescriptor {
        /**
         * {@inheritDoc}
         */
        @NonNull
        @Override
        public String getDisplayName() {
            return Messages.TagBuildStrategyImpl_displayName();
        }

        /**
         * Validates a tag-name regular expression.
         *
         * @param value the pattern to validate
         * @return the validation result
         */
        @Restricted(NoExternalUse.class) // stapler
        public FormValidation doCheckTagNamePattern(@QueryParameter String value) {
            if (StringUtils.isBlank(value)) {
                return FormValidation.ok();
            }
            try {
                Pattern.compile(value);
                return FormValidation.ok();
            } catch (PatternSyntaxException e) {
                return FormValidation.error(e.getMessage());
            }
        }
    }
}
