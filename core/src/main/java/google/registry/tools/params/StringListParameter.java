// Copyright 2023 The Nomulus Authors. All Rights Reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package google.registry.tools.params;

import static com.google.common.base.Preconditions.checkArgument;

import com.google.common.base.Splitter;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import java.util.List;

/**
 * Converter for lists of String params that omits any empty strings.
 *
 * <p>JCommander automatically parses a comma-separated list well enough, but it parses the empty
 * list, e.g. "--foo=" as a list consisting solely of the empty string, which is not what we want.
 */
public class StringListParameter extends ParameterConverterValidator<List<String>> {

  @Override
  public List<String> convert(String value) {
    if (Strings.isNullOrEmpty(value)) {
      return ImmutableList.of();
    }
    return Splitter.on(',').trimResults().omitEmptyStrings().splitToList(value);
  }

  /**
   * Strict variant that returns an empty list only when the raw argument is empty ({@code ""});
   * whitespace-only values, comma-only values, and empty comma-separated elements are rejected with
   * {@link IllegalArgumentException} (or {@link com.beust.jcommander.ParameterException} when wired
   * with {@code validateWith}) instead of silently clearing or dropping entries.
   */
  public static final class Strict extends ParameterConverterValidator<List<String>> {

    public Strict() {
      super("Must be empty or a comma-delimited list of non-empty values.");
    }

    @Override
    public List<String> convert(String value) {
      if (Strings.isNullOrEmpty(value)) {
        return ImmutableList.of();
      }
      List<String> elements = Splitter.on(',').trimResults().splitToList(value);
      checkArgument(
          elements.stream().noneMatch(String::isEmpty),
          "List must not contain empty elements: %s",
          value);
      return elements;
    }
  }
}
