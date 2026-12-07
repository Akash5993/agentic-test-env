package envtests.datalayer;

import envtests.support.Db;
import envtests.support.Env;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * D4: masking is deterministic. Recomputes the masking of every source customer and
 * compares it with the stored golden copy (non-destructive: golden is not rebuilt).
 * Needs tdm_owner because it reads source.
 */
@Tag("datalayer")
class MaskingDeterminismTest {

    @Test
    void d4_same_input_and_key_always_give_the_same_masked_value() {
        try (Db db = Db.owner()) {
            db.rows("SELECT set_config('tdm.mask_key', ?, false)", Env.MASK_KEY);

            assertThat(db.value("SELECT tdm.mask_ssn('666-02-1001') = tdm.mask_ssn('666-02-1001')")).isEqualTo(true);

            // Recomputing every field from source gives exactly the stored golden copy.
            assertThat(db.count("SELECT count(*) FROM source.customers s JOIN golden.customers g USING (customer_id)"))
                    .isEqualTo(db.count("SELECT count(*) FROM source.customers"));
            assertThat(db.rows("""
                    SELECT s.customer_id FROM source.customers s JOIN golden.customers g USING (customer_id)
                    WHERE g.ssn           <> tdm.mask_ssn(s.ssn)
                       OR g.first_name    <> tdm.mask_first_name(s.first_name)
                       OR g.last_name     <> tdm.mask_last_name(s.last_name)
                       OR g.address_line  <> tdm.mask_address(s.address_line)
                       OR g.city          <> tdm.mask_city(s.city)
                       OR g.postcode      <> tdm.mask_postcode(s.postcode)
                       OR g.date_of_birth <> tdm.mask_dob(s.date_of_birth, s.ssn)""")).isEmpty();

            // Same name in different rows -> same masked name (that's what keeps joins working).
            assertThat(db.count("""
                    SELECT count(*) FROM (
                        SELECT s.last_name FROM source.customers s JOIN golden.customers g USING (customer_id)
                        GROUP BY s.last_name HAVING count(DISTINCT g.last_name) > 1) x""")).isZero();

            // A different key gives a different result (the key really is part of the masking).
            String withDemoKey = (String) db.value("SELECT tdm.mask_ssn('666-02-1001')");
            db.rows("SELECT set_config('tdm.mask_key', 'another-key', false)");
            assertThat(db.value("SELECT tdm.mask_ssn('666-02-1001')")).isNotEqualTo(withDemoKey);
        }
    }
}
