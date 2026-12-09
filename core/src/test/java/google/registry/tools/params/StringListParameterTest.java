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

import static com.google.common.truth.Truth.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.beust.jcommander.ParameterException;
import org.junit.jupiter.api.Test;

/** Tests for {@link StringListParameter}. */
public class StringListParameterTest {

  private final StringListParameter instance = new StringListParameter();

  @Test
  void testSingleItem() {
    assertThat(instance.convert("foo")).containsExactly("foo");
  }

  @Test
  void testMultipleItems() {
    assertThat(instance.convert("foo,bar")).containsExactly("foo", "bar");
  }

  @Test
  void testOmitsEmpty() {
    assertThat(instance.convert("foo,,bar")).containsExactly("foo", "bar");
  }

  @Test
  void testEntirelyEmpty() {
    assertThat(instance.convert("")).isEmpty();
  }

  @Test
  void testStrict_rejectsEmptyElementsExceptWhenEntirelyEmpty() {
    StringListParameter.Strict strict = new StringListParameter.Strict();
    assertThat(strict.convert("")).isEmpty();
    assertThat(strict.convert("foo, bar")).containsExactly("foo", "bar").inOrder();
    strict.validate("--flag", "");
    strict.validate("--flag", "foo, bar");
    for (String invalid : new String[] {" ", ",", " , ", "foo,", "foo,,bar"}) {
      assertThrows(IllegalArgumentException.class, () -> strict.convert(invalid));
      ParameterException thrown =
          assertThrows(ParameterException.class, () -> strict.validate("--flag", invalid));
      assertThat(thrown)
          .hasMessageThat()
          .contains("--flag=" + invalid + " Must be empty or a comma-delimited list");
    }
  }
}
